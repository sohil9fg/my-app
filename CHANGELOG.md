# تاریخچه تغییرات پروژه هدفمند (CHANGELOG.md)

## نسخه ۲.۰ (تکمیل جامع مراحل ۴ تا ۱۴) — ۱۴۰۵/۰۹/۱۲ (۲۰۲۶-۱۲-۰۳)
### تکمیل کامل اپلیکیشن بومی هدفمند (`com.hadafmand.app`)، پیاده‌سازی تمامی زیرسیستم‌های عملیاتی و امنیتی، ۲۳۱ تست موفق و صفر خطای Lint

1. **تکالیف، امتحانات، پیوست‌ها و یادآورهای ۴ مرحله‌ای (مراحل ۴ و ۶):**
   - پیاده‌سازی `ManageAssignmentsAndExamsUseCase`، `AssignmentsViewModel`، `AssignmentAndExamDialogs` و ارتقای `AssignmentsScreen` با CRUD کامل، جستجو، فیلتر، نمره امتحان، Android Photo Picker و مجوز زمان‌اجرا `POST_NOTIFICATIONS`.
   - پیاده‌سازی `AttachmentStorageManager` (اعتبارسنجی Magic Bytes، مسیر خنثی نسبت به نسل `attachments/<fileName>`، قفل هم‌زمانی مشترک GC و محافظت از فایل‌های مشترک) و `AttachmentCleanupWorker`.
   - پیاده‌سازی `ReminderScheduler` و `ReminderNotificationWorker` با معماری ۴ مرحله‌ای مقاوم در برابر Crash و Race Condition و تطبیق استارتاپ (`reconcileRemindersOnStartup`).

2. **تقویم شمسی سه‌لایه و بررسی ماهانه اختیاری (مرحله ۵):**
   - پیاده‌سازی `CalendarOverlayStore` (ایزوله برای لایه‌های ۲ و ۳)، `MonthlyCalendarCheckManager` (Opt-in پیش‌فرض خاموش با پیش‌نمایش Diff و تأیید صریح کاربر)، `ManageCalendarUseCase`، `CalendarViewModel` و `CalendarScreen` تعاملی ماهانه/هفتگی.

3. **برنامه‌ریز هوشمند، تحلیل عملکرد و حافظه یادگیری صادقانه (مراحل ۷، ۸ و ۹):**
   - پیاده‌سازی `SmartStudyPlannerEngine` و `ManageStudyPlanUseCase` با پرهیز از تداخل کلاس‌ها، احترام به تعطیلات و حفظ `INITIAL_BASELINE` در برابر بازچینی تطبیقی.
   - پیاده‌سازی `StudyAnalyticsEngine` با نمودار ۷ روزه، استریک واقعی، سازگاری کامل API 24 (`java.util.Calendar`/`TimeZone`) و آستانه سخت‌گیرانه ۵ جلسه در ۳ روز متفاوت برای حافظه یادگیری.

4. **دستیار محلی فارسی، لاگ ممیزی و میزکار پژوهش علمی ایزوله (مراحل ۹ و ۱۰):**
   - پیاده‌سازی `PersianIntentParser`، `OperationAuditStore` و `LocalAssistantUseCase` با سپرهای امنیتی (رد دستکاری لایه ۱، SQL و حذف گروهی)، تشخیص تردید، پیش‌نمایش/تأیید و بازگردانی اعتبارسنجی‌شده با تشخیص تعارض (`ValidatedUndoResult`).
   - پیاده‌سازی `ResearchStore` و `ManageResearchUseCase` با دروازه تأیید پیش از اجرا، گزارش Markdown و صدور/ورود بسته قابل‌حمل JSON از طریق SAF.
   - پیاده‌سازی `SmartHubViewModel`، `SmartHubSections` و ارتقای `SmartScreen` به هاب ۴ بخشی.

5. **پشتیبان‌گیری و بازیابی رمزنگاری‌شده `.hdfbak` (مرحله ۱۱):**
   - پیاده‌سازی `KdfParameterPolicy`، `HdfbakFormat` (`AES-256-GCM` + `PBKDF2-HMAC-SHA256` + هدر ۴۵ بایتی AAD)، `BackupArchiveManager` (ضد ZIP Slip و Zip Bomb، پیش‌نمایش غیرمخرب، `fsync`، بازمحاسبه `SHA-256`، بازیابی نسل‌بندی‌شده و بازیابی پس از Crash)، `BackupViewModel` و `BackupSectionCard` در `ProfileScreen`.

6. **داشبورد زنده خانه، تزریق وابستگی و یکپارچه‌سازی کامل (مراحل ۴ تا ۱۳):**
   - پیاده‌سازی `HomeDashboardViewModel` و ارتقای `HomeScreen`، اتصال کامل `AppContainer`، `HadafmandApplication`، `HadafmandNavigation` و `MainActivity`.
   - حفظ کامل Room Schema v1 (`identityHash = 5de301454db6bbdd96ecc5259902ba06`، ۱۱ Entity، ۱۰ DAO، ۱۸ Trigger، ۲ Partial Unique Index، `ALL_MIGRATIONS = emptyArray()`).

7. **آزمون جامع، بستن بدهی فنی و راستی‌آزمایی نهایی (مراحل ۱۲ تا ۱۴):**
   - افزودن ۷ مجموعه تست جدید (از جمله `TimetableImageStoreApi24FallbackTest` برای بستن بدهی `P3E2-LOW-02`): مجموعاً **۲۳۱ تست موفق از ۲۳۱ تست در ۳۲ مجموعه تست** (`0` Failure / Error / Skipped).
   - رفع کامل ۵ خطای `NewApi` (API 24) و رسیدن به **۰ خطا در `lintDebug`**.
   - ساخت موفق Debug APK (`app-debug.apk`, `20.90 MB`) و به‌روزرسانی `README.md` و `docs/architecture_and_delivery_summary.md`.

---

## نسخه ۱.۵ تا ۱.۹ (مراحل ۱ تا ۳ زیرمرحله هـ)
- **مرحله ۱:** اسکلت بومی اندروید، فونت محلی `Vazirmatn`، پوسته RTL روشن/تاریک با DataStore و ناوبری ۵ تب اصلی.
- **مرحله ۲:** موتور تقویم شمسی دقیق (`JalaliCalendarEngine`, `SchoolClock`)، بسته تعطیلات رسمی (`OfficialHolidayPackManager`, `HolidayPackParser`)، و پایگاه داده Room Schema v1 با ۱۱ Entity، ۱۰ DAO، ۵ Repository، ۱۸ Trigger و ۲ Partial Unique Index.
- **مرحله ۳ (الف تا هـ):** راه‌اندازی اولیه (`Onboarding`)، مدیریت پروفایل دانش‌آموز، مدیریت دروس، برنامه هفتگی کلاس‌ها با تشخیص تداخل اتمیک و ذخیره امن تصویر برنامه هفتگی (`TimetableImageStore`) با ۲۱۷ تست موفق و تأیید ممیزی مستقل.
