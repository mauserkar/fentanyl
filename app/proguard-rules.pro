# Keep Apache MINA SSHD classes and ServiceLoader implementations
-keep class org.apache.sshd.** { *; }
-keep interface org.apache.sshd.** { *; }

# Keep BouncyCastle crypto providers and PEM/ASN.1 helpers
-keep class org.bouncycastle.** { *; }
-keep interface org.bouncycastle.** { *; }

# Keep EdDSA JCA provider and key classes
-keep class net.i2p.crypto.** { *; }
-keep interface net.i2p.crypto.** { *; }

# Preserve META-INF/services entries used by ServiceLoader
-keepdirectories META-INF/services/**

# Suppress warnings for optional desktop/server JVM APIs referenced by MINA SSHD and BouncyCastle
-dontwarn org.apache.sshd.**
-dontwarn org.bouncycastle.**
-dontwarn net.i2p.crypto.**
-dontwarn javax.naming.**
-dontwarn javax.management.**
-dontwarn org.slf4j.**
