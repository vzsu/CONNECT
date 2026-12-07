# The daemon module also contains the desktop entry point and desktop discovery/secret stores; their dependencies
# (jmdns, sqlite-jdbc, JNA, java.lang.management) are deliberately not packaged on Android and never loaded.
-dontwarn javax.jmdns.**
-dontwarn org.sqlite.**
-dontwarn app.cash.sqldelight.driver.jdbc.**
-dontwarn com.sun.jna.**
-dontwarn java.lang.management.**
-dontwarn dev.connect.daemon.desktop.**
-dontwarn org.slf4j.**
# Ktor server and kotlinx.serialization use reflection-free code paths, but keep the serializers of API DTOs.
-keepclassmembers class dev.connect.** { *** Companion; }
-keepclasseswithmembers class dev.connect.** { kotlinx.serialization.KSerializer serializer(...); }
