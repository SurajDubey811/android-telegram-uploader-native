-keep class org.drinkless.tdlib.** { *; }
-dontwarn org.drinkless.tdlib.**
-dontwarn com.google.errorprone.annotations.**
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keepclassmembers class * extends androidx.room.RoomDatabase {
    *;
}
