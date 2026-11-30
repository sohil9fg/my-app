# هدفمند (Hadafmand) — مرحله اول توسعه (اسکلت بومی اندروید)

اپلیکیشن بومی اندروید **هدفمند (Hadafmand)** بر مبنای **طرح فنی نسخه ۱.۵** با معماری **۱۰۰٪ آفلاین-محور (Offline-First)**، راست‌به‌چپ (RTL)، بدون سرور اختصاصی، بدون Firebase و بدون کلید API داخلی.

---

## ۱. دستاوردهای مرحله اول (Phase 1 Scope)

در این مرحله صرفاً اسکلت استاندارد، زیرساخت Gradle، پوسته فارسی، ناوبری و تست‌های اولیه پیاده‌سازی شده‌اند و کدهای مراحل بعدی (دیتابیس Room، موتور تقویم شمسی کامل، هوش مصنوعی سنگین، OCR و موتور پژوهش) وارد پروژه نشده‌اند:

1. **شناسه بسته و فضای نام (`Package` و `Namespace`):**
   - `namespace = "com.hadafmand.app"`
   - `applicationId = "com.hadafmand.app"`
2. **تنظیمات Gradle و حذف کامل Firebase:**
   - تمام وابستگی‌های Firebase (`firebase-bom`, `firebase-ai`, `firebase-appcheck-recaptcha`, `firebase-appcheck-debug`, `firebase-firestore`, `firebase-auth`) و پلاگین `com.google.gms.google-services` به طور کامل حذف شدند.
   - نسخه‌های سازگار ابزار ساخت حفظ شدند:
     - `Gradle Wrapper`: `9.3.1`
     - `AGP`: `9.1.1` | `Kotlin`: `2.4.21` | `Compose Compiler`: `2.4.21` | `KSP`: `2.3.5`
     - `Compose BOM`: `2024.09.00`
     - `Navigation Compose`: `2.8.9` (فعال)
     - `DataStore Preferences`: `1.1.7` (فعال — ذخیره انتخاب پوسته روشن/تاریک/سیستم)
     - `Coil Compose`: `2.7.0` (فعال — نمایش بنر و نشان محلی)
     - `WorkManager`: `2.10.0` (فعال و آماده زمان‌بندی محلی در مرحله دوم)
     - `Robolectric`: `4.16.1` (فعال برای تست‌های رابط کاربری و ناوبری روی JVM)
3. **پوسته فارسی روشن و تاریک با RTL و فونت محلی `Vazirmatn`:**
   - فایل فونت محلی در `app/src/main/res/font/vazirmatn.ttf` نصب و به تمامی سبک‌های `HadafmandTypography` متصل شده است.
   - جهت چیدمان راست‌به‌چپ (`LayoutDirection.Rtl`) در `HadafmandTheme` و `android:supportsRtl="true"` در `AndroidManifest.xml` اعمال شده است.
   - انتخاب پوسته (`مطابق سیستم` / `روشن` / `تاریک`) در صفحه پروفایل از طریق **DataStore Preferences** روی دستگاه ذخیره می‌شود.
4. **نوار ناوبری ۵ گزینه‌ای و صفحات اولیه:**
   - **خانه (`home`)**: بنر مطالعه با Coil، کارت‌های دسترسی سریع به ۴ بخش دیگر و وضعیت زیرساخت مرحله اول.
   - **تقویم (`calendar`)**: نوار روزهای هفته تقویم ایران (شنبه تا جمعه با برجسته‌سازی جمعه و نشان `Asia/Tehran`) و اسکلت آماده مرحله دوم.
   - **تکالیف (`assignments`)**: فیلترهای تعاملی (`همه`، `تکالیف`، `امتحانات`) و وضعیت خالی آماده اتصال به Room.
   - **هوشمند (`smart`)**: نمایش شفاف مرزهای مرحله اول و معرفی ساختار برنامه‌ریز هوشمند، حافظه یادگیری و پژوهش علمی.
   - **پروفایل (`profile`)**: تغییر زنده پوسته روشن/تاریک/سیستم با DataStore و نمایش تضمین‌های حریم خصوصی (`allowBackup="false"`).

---

## ۲. ساختار پوشه‌های کد منبع (`com.hadafmand.app`)

```text
app/src/main/java/com/hadafmand/app/
├── MainActivity.kt
├── core/
│   └── preferences/
│       └── ThemePreferencesRepository.kt
└── ui/
    ├── navigation/
    │   └── HadafmandNavigation.kt
    ├── screens/
    │   ├── AssignmentsScreen.kt
    │   ├── CalendarScreen.kt
    │   ├── HomeScreen.kt
    │   ├── ProfileScreen.kt
    │   └── SmartScreen.kt
    └── theme/
        ├── Color.kt
        ├── Theme.kt
        └── Type.kt
```

---

## ۳. دستورات ساخت و اجرای تست‌ها

### در ویندوز (PowerShell / CMD):
```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

### در لینوکس / مک:
```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

---

## ۴. محدوده و مرزهای شفاف مرحله اول

- **بدون سرور و بدون کلید API:** هیچ اتصال شبکه‌ای، سرور اختصاصی یا کلید API در کد وجود ندارد.
- **بدون Firebase:** صفر وابستگی و صفر پلاگین Firebase در فایل‌های Gradle.
- **عدم ورود کدهای مراحل آینده:** جداول Room، موتور تقویم شمسی نجومی، پشتیبان‌گیری رمزنگاری‌شده `.hdfbak`، هوش مصنوعی سنگین، OCR و موتور پژوهش در مراحل بعدی (پس از تأیید مرحله اول) اضافه خواهند شد.
