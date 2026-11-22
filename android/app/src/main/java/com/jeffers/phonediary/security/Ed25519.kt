package com.jeffers.phonediary.security

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Provider
import java.security.Signature

/**
 * Ed25519 primitives, bound to a specific BouncyCastle *instance*.
 *
 * Why not `Security.addProvider(...)` plus `getInstance("Ed25519", "BC")`?
 * Because Android already registers a provider named `BC` — a stripped build
 * that has no Ed25519 — so `addProvider` is a no-op there and the lookup
 * resolves to the platform's provider, which throws:
 *
 *     java.security.NoSuchAlgorithmException: no such algorithm: Ed25519 for provider BC
 *
 * Passing the provider object skips name resolution entirely, so the same code
 * works on a JVM (no BC registered) and on Android (a different BC registered
 * under the same name). A unit test that registered a fake `BC` first would
 * have caught this; the device did.
 */
object Ed25519 {

    val provider: Provider = BouncyCastleProvider()

    fun keyPairGenerator(): KeyPairGenerator = KeyPairGenerator.getInstance("Ed25519", provider)

    fun signature(): Signature = Signature.getInstance("Ed25519", provider)

    fun keyFactory(): KeyFactory = KeyFactory.getInstance("Ed25519", provider)
}
