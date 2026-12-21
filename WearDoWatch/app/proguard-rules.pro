# Keep kotlinx.serialization generated serializers and models
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class org.aralozkaya.weardo.shared.model.** {
    *** Companion;
}
-keepclasseswithmembers class org.aralozkaya.weardo.shared.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class org.aralozkaya.weardo.shared.model.**$$serializer { *; }
-keepclassmembers class org.aralozkaya.weardo.shared.sync.** {
    *** Companion;
}
-keepclasseswithmembers class org.aralozkaya.weardo.shared.sync.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class org.aralozkaya.weardo.shared.sync.**$$serializer { *; }
-keepclassmembers class org.aralozkaya.weardo.shared.data.repository.StoredCredentialsPayload {
    *** Companion;
}
-keepclasseswithmembers class org.aralozkaya.weardo.shared.data.repository.StoredCredentialsPayload {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class org.aralozkaya.weardo.shared.data.repository.StoredCredentialsPayload$$serializer { *; }

# biweekly loads package-relative classpath resources (biweekly/biweekly.properties,
# biweekly/messages.properties) via Class.getResourceAsStream / ResourceBundle and uses
# reflection across scribes, properties, components, and CaseClasses parameters.
# Renaming or moving biweekly classes out of the biweekly package breaks resource lookup.
-keep class biweekly.** { *; }
-keep class com.github.mangstadt.vinnie.** { *; }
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
