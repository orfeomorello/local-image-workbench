# Keep JNI native methods and native -> Kotlin callbacks on InferenceService
-keep class com.localimage.workbench.InferenceService {
    public static *** native*(...);
    public static void onNativeProgress(java.lang.String, java.lang.String, long, long);
}
-keepclassmembers class com.localimage.workbench.InferenceService {
    @androidx.annotation.Keep <methods>;
    native <methods>;
    public static void onNativeProgress(java.lang.String, java.lang.String, long, long);
}
-keepclassmembers class com.localimage.workbench.InferenceService$Companion {
    native <methods>;
    public void onNativeProgress(java.lang.String, java.lang.String, long, long);
}
-keepclassmembers class * {
    native <methods>;
}

# Keep WorkManager workers instantiated via reflection
-keep class com.localimage.workbench.DownloadWorker { <init>(...); }
-keep class com.localimage.workbench.VaultTtlWorker { <init>(...); }
-keep class * extends androidx.work.ListenableWorker { <init>(...); }
