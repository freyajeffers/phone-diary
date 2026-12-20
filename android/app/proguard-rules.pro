# BouncyCastle Ed25519 is reached through JCA name lookup and must survive R8.
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.math.ec.rfc8032.** { *; }
-keep class org.bouncycastle.crypto.params.Ed25519* { *; }
-keep class org.bouncycastle.crypto.signers.Ed25519* { *; }
-keep class org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator { *; }
