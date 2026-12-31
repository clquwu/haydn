# What shrinking can't see, because it is only reached by name.

# The calling library's native code looks up its classes and methods.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
# The library doesn't contain this one, and nothing calls the method that mentions it.
-dontwarn org.jni_zero.JniZeroJni

# Coppice's native code calls these on our lambdas. Without the interface's own method, shrinking takes
# the method out of the lambda, because no Kotlin code calls it.
-keep interface org.coppice.client.CoppiceApprovalPolicy { *; }
-keep interface org.coppice.client.CoppiceByteTransport { *; }
-keep interface org.coppice.client.CoppiceKeyProvider { *; }

# WorkManager opens its database and makes our workers by name.
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }

# Crash reports stay readable, and the same crash looks the same in every version.
-keep,allowshrinking,allowoptimization class chat.haydn.** { *; }
-keep,allowshrinking,allowoptimization class org.coppice.** { *; }
-keepattributes SourceFile,LineNumberTable
