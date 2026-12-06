# Keep Blink protocol & data models
-keep class com.creeperof.blink.protocol.** { *; }
-keep class com.creeperof.blink.data.** { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# JSch SFTP crypto & channel classes loaded dynamically via Class.forName
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**

# Apache Commons Net FTP
-dontwarn org.apache.commons.net.**
