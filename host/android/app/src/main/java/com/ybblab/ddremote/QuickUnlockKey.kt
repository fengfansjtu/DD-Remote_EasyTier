// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Only the controller's public key crosses the wire. No password or reusable signed assertion is stored. */
internal class QuickUnlockKey private constructor(private val key: PublicKey, private val signatureAlgorithm: String) {
    fun verifies(challenge: String, signature: String): Boolean {
        if (signature.length !in 1..MAX_ENCODED_LENGTH) return false
        return runCatching {
            Signature.getInstance(signatureAlgorithm).run {
                initVerify(key)
                update(("DD-Remote quick unlock v1:" + challenge).toByteArray(Charsets.UTF_8))
                verify(Base64.getDecoder().decode(signature))
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val MAX_ENCODED_LENGTH = 1024
        private val p256 by lazy {
            AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
        }

        fun parse(algorithm: String, publicKey: String): QuickUnlockKey? {
            if (publicKey.length !in 1..MAX_ENCODED_LENGTH) return null
            return runCatching {
                val bytes = Base64.getDecoder().decode(publicKey)
                val spec = X509EncodedKeySpec(bytes)
                val key = when (algorithm) {
                    "ES256" -> {
                        val ec = KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
                        val params = ec.params
                        require(params.curve == p256.curve && params.order == p256.order &&
                            params.generator == p256.generator && params.cofactor == p256.cofactor)
                        QuickUnlockKey(ec, "SHA256withECDSA")
                    }
                    "RS256" -> {
                        val rsa = KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey
                        require(rsa.modulus.bitLength() in 2048..4096)
                        require(rsa.publicExponent.bitLength() in 2..32 && rsa.publicExponent.testBit(0))
                        QuickUnlockKey(rsa, "SHA256withRSA")
                    }
                    else -> return null
                }
                require(key.key.encoded.contentEquals(bytes))
                key
            }.getOrNull()
        }
    }
}
