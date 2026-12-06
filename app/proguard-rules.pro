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

# SMBJ (SMB2/3) & BouncyCastle / MBassy / SLF4J
-keep class com.hierynomus.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
-dontwarn javax.el.**
-dontwarn org.slf4j.**
-dontwarn javax.security.**

# EMC NFSv3 client
-keep class com.emc.ecs.nfsclient.** { *; }
-dontwarn com.emc.ecs.nfsclient.**
-dontwarn org.apache.commons.logging.**
-dontwarn java.lang.management.**
