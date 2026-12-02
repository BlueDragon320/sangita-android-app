# Keep kotlinx.serialization models and generated serializers
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
    @kotlinx.serialization.Serializable <init>(...);
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.sangita.app.**$$serializer { *; }
-keepclassmembers class com.sangita.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.sangita.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep Room database, DAOs, Entities, FTS4 tables, and DatabaseViews
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Dao interface * { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Fts4 class * { *; }
-keep @androidx.room.DatabaseView class * { *; }
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# Keep Media3 ExoPlayer & Session
-keep class androidx.media3.** { *; }
-keep interface androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Keep Retrofit & OkHttp
-keepattributes Exceptions
-keep interface com.sangita.app.data.remote.api.** { *; }
-keep class com.sangita.app.data.remote.dto.** { *; }
-keep class retrofit2.** { *; }
-keepclasseswithmembers class * {
    @retrofit2.http.* <methods>;
}
-dontwarn retrofit2.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep interface okhttp3.WebSocket { *; }
-keep class okhttp3.WebSocket** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

# Keep Socket.IO & org.json
-keep class io.socket.** { *; }
-keep class org.json.** { *; }
-dontwarn io.socket.**

# Keep Domain models & WorkManager workers
-keep class com.sangita.app.domain.model.** { *; }
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.sangita.app.sync.SangitaSyncWorker { *; }
