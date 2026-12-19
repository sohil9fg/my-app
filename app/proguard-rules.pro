# Hadafmand Release ProGuard / R8 Rules
# Preserves stack trace line numbers, Room DB entities/DAOs, WorkManager workers, and LiteRT-LM JNI bindings.

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Room Database & Entities
-keep class com.hadafmand.app.data.local.db.** { *; }
-keep class com.hadafmand.app.data.local.entity.** { *; }
-keep class com.hadafmand.app.data.local.dao.** { *; }

# WorkManager CoroutineWorkers (instantiated via reflection)
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.hadafmand.app.core.holidays.MonthlyCalendarCheckWorker { *; }

# Google AI Edge LiteRT-LM native/JNI runtime bindings
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
