# BouncyCastle Ed25519 is reached through JCA name lookup and must survive R8.
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.math.ec.rfc8032.** { *; }
-keep class org.bouncycastle.crypto.params.Ed25519* { *; }
-keep class org.bouncycastle.crypto.signers.Ed25519* { *; }
-keep class org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator { *; }

# R8 parallel argument propagation can non-deterministically strengthen
# FlowKt__LimitKt.emitAbort$FlowKt__LimitKt (and its synthetic accessor
# access$emitAbort$FlowKt__LimitKt) from Continuation to ContinuationImpl
# across clean builds, breaking APK reproducibility.
# Pin their signatures while still allowing shrinking and obfuscation.
-keepclassmembers,allowshrinking,allowobfuscation class kotlinx.coroutines.flow.FlowKt__LimitKt {
    *** *emitAbort$FlowKt__LimitKt(...);
}
