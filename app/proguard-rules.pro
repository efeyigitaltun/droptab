-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault

# Ktor CIO uses reflective engine/service loading and serialization metadata.
-keep class io.ktor.** { *; }

# Preserve generated Kotlinx Serialization serializers and their annotations.
-keep @kotlinx.serialization.Serializable class * { *; }
-keep class **$$serializer { *; }
-keepclassmembers class **$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

# ZXing is loaded through the QR generation path.
-keep class com.google.zxing.** { *; }

# Keep the Play Billing API surface used by BillingClient and callbacks.
-keep class com.android.billingclient.** { *; }
-dontwarn com.android.billingclient.**

# Ktor references optional JWT/OpenAPI and JVM debug APIs not shipped on Android.
-dontwarn io.ktor.server.auth.jwt.JWTAuthenticationProvider
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
