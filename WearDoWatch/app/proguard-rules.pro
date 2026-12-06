# Keep kotlinx.serialization generated serializers and models
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class org.aralozkaya.weardo.shared.model.** {
    *** Companion;
}
-keepclasseswithmembers class org.aralozkaya.weardo.shared.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class org.aralozkaya.weardo.shared.model.**$$serializer { *; }

# biweekly uses reflection and service loading for RFC 5545 scribes/properties
-keep class biweekly.io.scribe.** { *; }
-keep class biweekly.property.** { *; }
-keep class biweekly.component.** { *; }
-dontwarn biweekly.**
-dontwarn com.fasterxml.jackson.**

# Room generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class org.aralozkaya.weardo.shared.data.db.** { *; }

# Android manifest entry points
-keep public class * extends androidx.wear.tiles.TileService
-keep public class * extends androidx.wear.watchface.complications.datasource.ComplicationDataSourceService
-keep public class * extends com.google.android.gms.wearable.WearableListenerService
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
