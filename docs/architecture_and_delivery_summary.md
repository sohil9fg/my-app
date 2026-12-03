# خلاصه معماری، امنیت و تحویل کامل اپلیکیشن هدفمند (Hadafmand)

این سند خلاصه فنی نسخه تکمیل‌شده اپلیکیشن بومی اندروید **هدفمند (`com.hadafmand.app`)** از مرحله ۰ تا مرحله ۱۴ است.

---

## ۱. ساختار ماژول‌ها و بسته‌ها (`105` فایل Kotlin اصلی + `32` مجموعه تست)

```text
app/src/main/java/com/hadafmand/app/
├── HadafmandApplication.kt            # نقطه آغازین + تطبیق بازیابی پشتیبان، یادآورها و GC در استارتاپ
├── MainActivity.kt                    # Activity اصلی + Edge-to-Edge + اتصال ViewModelFactoryها
├── di/
│   └── AppContainer.kt                # تزریق وابستگی دستی برای Repositoryها، Storeها و UseCaseها
├── core/
│   ├── backup/                        # KdfParameterPolicy, HdfbakFormat, BackupArchiveManager
│   ├── calendar/                      # JalaliCalendarEngine, SchoolClock, JalaliDate
│   ├── holidays/                      # OfficialHolidayPackManager, HolidayPackParser, CalendarOverlayStore, MonthlyCalendarCheckManager
│   ├── preferences/                   # ThemePreferencesRepository, StudyPreferencesRepository
│   ├── storage/                       # TimetableImageStore, AttachmentStorageManager, OperationAuditStore, ResearchStore
│   └── work/                          # ReminderScheduler, ReminderNotificationWorker, AttachmentCleanupWorker
├── data/
│   ├── local/
│   │   ├── db/                        # HadafmandDatabase (v1), HadafmandMigrations, HadafmandDatabaseTriggers
│   │   ├── dao/                       # 10 DAOs
│   │   └── entity/                    # 11 Entities
│   └── repository/                    # AcademicRepository, MetadataRepository, StudyPlanRepository, ReminderRepository, AttachmentRepository
├── domain/
│   ├── analytics/                     # StudyAnalyticsEngine (گزارش ۷ روزه + حافظه یادگیری صادقانه)
│   ├── assignments/                   # AssignmentExamModels, ManageAssignmentsAndExamsUseCase
│   ├── assistant/                     # PersianIntentParser, LocalAssistantUseCase (Guardrails + Preview/Confirm + Validated Undo)
│   ├── calendar/                      # ManageCalendarUseCase (تلفیق سه‌لایه تقویم + دستور کار روزانه)
│   ├── onboarding/                    # CompleteOnboardingUseCase
│   ├── planner/                       # SmartStudyPlannerEngine, ManageStudyPlanUseCase
│   ├── profile/                       # ManageStudentProfileUseCase
│   ├── research/                      # ManageResearchUseCase (پژوهش ایزوله + بسته قابل‌حمل JSON)
│   ├── schedule/                      # ClassSessionConflictChecker, ManageWeeklyScheduleUseCase, ManageTimetableImageUseCase
│   └── subject/                       # ManageSubjectsUseCase
└── ui/
    ├── assignments/                   # AssignmentsViewModel, AssignmentAndExamDialogs
    ├── calendar/                      # CalendarViewModel
    ├── home/                          # HomeDashboardViewModel
    ├── navigation/                    # HadafmandNavigation (5-tab NavigationBar / NavigationRail)
    ├── onboarding/                    # OnboardingViewModel, OnboardingScreen
    ├── profile/                       # ProfileViewModel, BackupViewModel, BackupSectionCard
    ├── schedule/                      # WeeklyScheduleViewModel, WeeklyScheduleScreen, TimetableImageSection
    ├── screens/                       # HomeScreen, CalendarScreen, AssignmentsScreen, SmartScreen, ProfileScreen
    ├── smart/                         # SmartHubViewModel, SmartHubSections (4-segment Hub)
    ├── subjects/                      # SubjectsViewModel, SubjectsScreen
    └── theme/                         # Color, Type (Vazirmatn), Theme (RTL)
```

---

## ۲. قفل یکپارچگی پایگاه داده (Room Schema v1)

| ویژگی | مقدار راستی‌آزمایی‌شده |
|---|---|
| `version` | `1` |
| `identityHash` | `5de301454db6bbdd96ecc5259902ba06` |
| تعداد Entityها | `11` |
| تعداد DAOها | `10` |
| تعداد Repositoryها | `5` |
| تعداد Triggerهای SQLite | `18` (`PRAGMA recursive_triggers = ON`) |
| ایندکس‌های یکتای جزئی | `2` (تک‌برنامه فعال روزانه + یکتایی عنوان درس فعال) |
| `ALL_MIGRATIONS` | `emptyArray()` |
| سیاست خطا | بدون `fallbackToDestructiveMigration`، بدون `allowMainThreadQueries` در کد تولیدی |

---

## ۳. خلاصه تضمین‌های امنیتی و حریم خصوصی

1. **آفلاین-محور و بدون سرور:** صفر وابستگی Firebase، صفر کلید API داخلی، `android:allowBackup="false"`.
2. **حداقل مجوزها:** عدم استفاده از `READ_EXTERNAL_STORAGE` / `READ_MEDIA_IMAGES`؛ استفاده از Photo Picker و SAF. تنها مجوز زمان‌اجرا `POST_NOTIFICATIONS` برای یادآورها در Android 13+.
3. **تقویم سه‌لایه و ضدجعل:** لایه ۱ فقط‌خواندنی و ایزوله از لایه‌های ۲ و ۳؛ بسته‌های وارداتی بدون امضای PKI هرگز اجازه ادعای `OFFICIAL_VERIFIED` ندارند.
4. **پشتیبان `.hdfbak`:** `AES-256-GCM` با هدر ۴۵ بایتی به‌عنوان `AAD`، `PBKDF2-HMAC-SHA256` (`600,000` هدف / `150,000` کف / `2,000,000` سقف)، ضد ZIP Slip و Zip Bomb، بازیابی نسل‌بندی‌شده با `fsync` و بازمحاسبه `SHA-256` مقصد.
5. **دستیار محلی ایمن:** تمامی تغییرات از مسیر UseCaseها عبور می‌کنند، پیش‌نمایش و تأیید اجباری دارند، در لاگ ممیزی ثبت می‌شوند و تنها با بررسی عدم تعارض (`ConflictDetected`) قابل بازگردانی هستند.
6. **بدهی فنی بسته‌شده (`P3E2-LOW-02`):** مسیر جایگزین pre-API-26 در `TimetableImageStore` با تست مستقل `@Config(sdk = [24])` در `TimetableImageStoreApi24FallbackTest` پوشش داده شد.

---

## ۴. گزارش راستی‌آزمایی نهایی

- **تست‌ها:** `231` تست موفق از `231` تست در `32` مجموعه تست (`0` Failure، `0` Error، `0` Skipped).
- **Android Lint:** `0` Error (`40` Warning غیرخطای استاندارد کتابخانه‌ها و منابع قالب اولیه).
- **Debug APK:** `app/build/outputs/apk/debug/app-debug.apk` (`21,910,644` بایت / `20.90 MB`).
- **محدودیت‌های شفاف محیط:** محیط ساخت فاقد Android Emulator/ADB زنده و مخزن `.git` است؛ همچنین OCR آفلاین و LLM سنگین طبق خط قرمز طرح فنی وارد پروژه نشده‌اند.
