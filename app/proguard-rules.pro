# Keep WorkManager Worker classes instantiated via reflection
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep DayLog app classes clean if inspected in crash stack traces
-keepattributes SourceFile,LineNumberTable
