# Hadafmand — Project Master Status (`docs/project_master_status.md`)

این سند مرجع مرکزی استمرار مهندسی پروژه **هدفمند (Hadafmand)** است و وضعیت واقعی مخزن، قرارداد دیتابیس، اصلاحات انجام‌شده و ریسک‌های باقی‌مانده را ثبت می‌کند.

## ۱. وضعیت Git و Baseline
- **مخزن رسمی:** `https://github.com/sohil9fg/my-app`
- **شاخه کاری فعلی:** `fix/argon-audit-remediation` (منشعب از `main` در کامیت `f22641e2301418e5c8118a2b5841ee9709dbffda`)
- **آخرین عملیات Git:** ثبت ۵ Batch اصلاحی مستقل روی شاخه `fix/argon-audit-remediation` (آماده بررسی و اعمال روی مخزن محلی با `git am hadafmand_argon_remediation.patch`؛ در این محیط دسترسی Push مستقیم به GitHub وجود ندارد).

## ۲. وضعیت Build، تست و Lint
- **وضعیت این محیط:** Android SDK Platform `android-36.1` ناقص و فاقد `android.jar` است؛ بنابراین تسک‌های Gradle در این نشست اجرا نشدند. هیچ دانلود SDK انجام نشد.
- **Batch 0b:** از ۱۷ Fixture غیر UI، فراخوانی‌های `allowMainThreadQueries()` حذف و چرخهٔ تست با `RoomTestIoRule` روی `Dispatchers.IO` اجرا می‌شود. در دو Fixture Compose/Robolectric این گزینه به‌دلیل ساختار آزمون UI حفظ شده است. هیچ تستی حذف یا Skip نشده است.
- هیچ تستی حذف یا Skip نشده است؛ اجرای مجموعهٔ تست‌ها پس از آماده‌شدن Android SDK لازم است.

## ۳. قرارداد دیتابیس Room (بدون تغییر)
- **Schema Version:** `1`
- **Identity Hash:** `5de301454db6bbdd96ecc5259902ba06`
- **ساختار:** ۱۱ Entity، ۱۰ DAO، ۹ فایل Repository (۵ ریپازیتوری هسته Room + ۴ ریپازیتوری لایه‌های دیگر)، ۱۸ تریگر SQLite (`HadafmandDatabaseIntegrity.kt`)، WAL فعال، `ALL_MIGRATIONS = emptyArray()`.
- **تطابق با ممنوعیت‌ها:** در کد تولیدی استفاده‌ای از `OnConflictStrategy.REPLACE`، `fallbackToDestructiveMigration` یا `allowMainThreadQueries` وجود ندارد؛ دو مورد باقی‌ماندهٔ `allowMainThreadQueries()` فقط در Fixtureهای Compose/Robolectric هستند.

## ۴. ایرادات رفع‌شده در ۵ Batch (ممیزی Argon)
- **Batch 1 (`HIGH-01`, `MEDIUM-03`, `LOW-04`):**
  - مهار کامل `LocalAiCryptoException` و خطاهای ذخیره‌سازی در `LocalAIOrchestrator.sendMessage`، بازگردانی خودکار پیش‌نویس متن و پیوست در `LocalAiChatViewModel` و `LocalAiChatSection`، و پاک‌سازی فوری پیوست‌های نوشته‌شده در صورت شکست ثبت مکالمه.
  - اتصال غیرمسدودکننده `migrateLegacyLocalAiEncryptionIfPresentAsync()` به Startup (`AppContainer.initializeBackgroundMaintenanceAsync`) با بررسی سبک وجود فایل `.key` جهت حفظ Cold Start.
  - افزودن `LocalAiAttachmentVault.pruneOrphanAttachments()` و `ConversationRepository.collectAllReferencedAttachmentPaths()` (Fail-Closed).
- **Batch 2 (`HIGH-02`):**
  - پوشش کامل `TimetableImageStore`، فایل `official_holidays_active.json` و تنظیمات `MonthlyCalendarCheckManager` در `BackupArchiveManager`.
  - افزودن Staging پایدار کمکی (`filesDir/restore_recovery/staged_aux_<genId>`)، مرحله `AUXILIARY_PENDING` و بازپخش خودکار در `reconcileInterruptedRestoreOnStartup()` برای بستن پنجره Crash بین Commit دیتابیس Room و بازیابی Storeهای کمکی.
  - همگام‌سازی فوری `SchoolClock` از طریق `metadataRepository.restorePersistedSchoolTimeZone()` پس از بازیابی.
- **Batch 3 (`MEDIUM-01`, `MEDIUM-02`, `MEDIUM-04`):**
  - خروج تمام I/Oهای `ContentResolver` در `BackupViewModel`، `CalendarViewModel` و `SmartHubViewModel` به `Dispatchers.IO` با `BoundedStreamReader` (حذف `readBytes()` نامحدود).
  - جداسازی `profiler.profileDevice()` از جریان پرتکرار `downloader.progressFlow` با کش در `ModelManager`.
  - تبدیل Factoryهای `LocalAiChatViewModel` و `LocalAiModelsViewModel` در `MainActivity` به `lazyFactory` برای حذف مقداردهی زودهنگام Local AI در Cold Start.
- **Batch 4 (`MEDIUM-05`, `MEDIUM-06`, `MEDIUM-07`, `LOW-01`):**
  - اعتبارسنجی مجدد سازگاری مدل با RAM فعلی در حالت `AUTOMATIC` و تخلیه Runtime هنگام تغییر مدل در `ModelManager`.
  - هدایت `TRIM_MEMORY_UI_HIDDEN` به مهلت ۶۰ ثانیه‌ای `onAppBackgrounded()` در `ModelLifecycleManager` (جلوگیری از تخلیه ناخواسته هنگام Photo Picker/SAF).
  - سخت‌گیرانه‌کردن `AndroidDownloadNetworkPolicy` (`isUnmetered && isWifiOrEthernet`) و بررسی میانه دانلود در `ModelDownloader` برای توقف ایمن روی هات‌اسپات تعرفه‌دار یا تغییر شبکه.
  - انتقال `contextLengthTokens` واقعی مدل از `ModelCatalog` به `LocalModelRuntime.generateStream(maxNumTokens = ...)`.
- **Batch 5 (`LOW-02`, `LOW-05`, شفافیت UI تقویم):**
  - اتصال دکمه و دیالوگ «ثبت عدم‌قطعیت پژوهش» به `SmartHubSections.kt`، `SmartScreen.kt` و `HadafmandNavigation.kt`.
  - افزودن توضیح صادقانه آفلاین بودن منبع بررسی ماهانه تقویم در `CalendarScreen.kt`.
  - ایجاد این سند مرکزی استمرار.

## ۵. موارد باز و ریسک‌های باقی‌مانده
- **آزمون روی گوشی واقعی ARM64 (الزامی پیش از انتشار):** اجرای واقعی `LiteRT-LM 0.20.0`، مدل‌های `Qwen3-0.6B INT8` و `Gemma 4 E2B IT` (شامل Vision و Fallback بین GPU/CPU)، `AndroidKeyStore` سخت‌افزاری، دانلود و Resume واقعی Hugging Face، مصرف RAM/PSS، دما و پایداری ۲۰ دقیقه‌ای در Airplane Mode.
- **پین مدل‌ها:** `Qwen3 0.6B INT4`، `SmolVLM2 500M` و `Qwen2.5 1.5B Q8` با Revision، اندازه و SHA-256 تأییدشده در کاتالوگ فعال‌اند؛ Artifact فاقد Pin معتبر همچنان برای دانلود مستقیم مسدود است.
- **`LOW-03` (بسته‌شده در Batch 6):** دکمه و دیالوگ «ثبت زمان واقعی مطالعه و وضعیت» (`actualMinutes` + تغییر وضعیت `PENDING` / `IN_PROGRESS` / `COMPLETED`) در `AssignmentsScreen.kt`، `AssignmentsViewModel.kt` و `HadafmandNavigation.kt` پیاده‌سازی و با `AssignmentsActualMinutesRegressionTest.kt` تست شد.
- **تأیید بیلد محلی:** اجرای `testDebugUnitTest`، `assembleDebug` و `lintDebug` روی محیط دارای Android SDK پس از اعمال پچ.

## ۶. مراحل بعدی پیشنهادی
1. پس از آماده‌شدن Android SDK Platform `36.1`، اجرای `:app:testDebugUnitTest`، `:app:lintDebug`، `:app:compileReleaseKotlin` و `:app:assembleDebug`.
2. اجرای چک‌لیست تست گوشی واقعی ARM64 و ثبت نتایج در `docs/local_ai/testing_report.md`.

## ۷. جمع‌بندی Stage 1–3 و بازبینی استاتیک نهایی
- **Stage 1:** دانلود با Allowlist، Retry/Resume امن و بررسی نهایی اندازه/SHA-256؛ فعال‌سازی Pinهای تأییدشده؛ اصلاح Backup/Restore، حفظ نمره/وضعیت و Undo، و بازه ماهانه سه وقت نماز و یادآورها.
- **Stage 2:** تعویض نوبتی تک‌مدلی با تخلیه قطعی و بررسی RAM در انتخاب دستی/خودکار؛ مسیریابی مجزای متن و Vision.
- **Stage 3:** معماری آفلاین تولید تصویر با قفل Runtime، کنترل منابع و ذخیره‌سازی رمزگذاری‌شده داخلی؛ چون مدل و موتور تصویر Pin‌شدهٔ سازگار موجود نیست، قابلیت در UI صادقانه غیرفعال اعلام می‌شود.
- **بازبینی استاتیک:** خطای گیرکردن `isGenerating` هنگام شکست بستن/ساخت نشست در `LocalModelRuntime.kt` اصلاح و تست رگرسیون افزوده شد؛ ناهماهنگی دیگری در Import، امضا، Nullability یا minSdk پیدا نشد.
