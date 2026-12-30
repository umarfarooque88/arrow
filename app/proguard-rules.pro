# Both are looked up by name through Java's security providers.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.pqc.jcajce.provider.** { *; }
-keep class net.schmizz.sshj.** { *; }
-keep class com.hierynomus.** { *; }
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.login.**
-dontwarn org.slf4j.**
-dontwarn java.net.UnixDomainSocketAddress
-dontwarn java.net.StandardProtocolFamily
-dontwarn javax.crypto.KEM**
# Only for reading key files, which Arrow never does.
-dontwarn org.bouncycastle.openssl.**
-dontwarn org.bouncycastle.operator.**
