// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.controller

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.Executor

/** One authentication per operation. Only the public key and challenge signatures leave Android Keystore. */
internal class QuickUnlock(private val activity: FragmentActivity, private val worker: Executor) {
    private val authenticators = if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG
    private var prompt: BiometricPrompt? = null
    var busy = false
        private set

    fun cancel() = prompt?.cancelAuthentication()

    fun request(message: JSONObject, reply: (JSONObject) -> Unit) {
        val id = message.optString("id")
        if (!id.matches(Regex("[0-9a-f]{32}"))) return
        val failure = JSONObject().put("id", id).put("ok", false)
        if (busy) return reply(failure)
        val op = message.optString("op")
        val scope = message.optString("scope")
        val challenge = message.optString("challenge")
        val success = JSONObject().put("id", id).put("ok", true)
        busy = true
        fun finish(answer: JSONObject) {
            activity.runOnUiThread {
                busy = false
                prompt = null
                reply(answer)
            }
        }
        worker.execute {
            try {
                if (op == "available") {
                    val available = BiometricManager.from(activity).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
                    return@execute finish(if (available) success else failure)
                }
                require(scope.matches(Regex("[0-9a-f]{64}")))
                val alias = "ddremote.quick.$scope"
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (op == "delete") {
                    store.deleteEntry(alias)
                    return@execute finish(success)
                }
                val data = when (op) {
                    "enable" -> ByteArray(32).also { SecureRandom().nextBytes(it) }
                    "sign" -> {
                        require(challenge.length == 44)
                        val nonce = Base64.getDecoder().decode(challenge)
                        require(nonce.size == 32 && Base64.getEncoder().encodeToString(nonce) == challenge)
                        "DD-Remote quick unlock v1:$challenge".toByteArray(Charsets.UTF_8)
                    }
                    else -> error("Unknown operation")
                }
                val signer = prepare(store, alias, op == "enable")
                val publicKey = store.getCertificate(alias).publicKey.encoded
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    runCatching {
                        authenticate(signer) { approved ->
                            if (!approved) return@authenticate finish(failure)
                            worker.execute {
                                val answer = runCatching {
                                    signer.update(data)
                                    val signed = signer.sign()
                                    if (op == "enable") {
                                        success.put("algorithm", "ES256").put("publicKey", Base64.getEncoder().encodeToString(publicKey))
                                    } else success.put("signature", Base64.getEncoder().encodeToString(signed))
                                }.getOrDefault(failure)
                                finish(answer)
                            }
                        }
                    }.onFailure { finish(failure) }
                }
            } catch (_: Exception) {
                finish(failure)
            }
        }
    }

    private fun prepare(store: KeyStore, alias: String, enroll: Boolean): Signature {
        fun signer(key: PrivateKey) = Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
        try {
            (store.getKey(alias, null) as? PrivateKey)?.let { return signer(it) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            if (!enroll) throw e
        }
        require(enroll)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
        // Before Android 11 only strong biometrics can authorize a single cryptographic operation.
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
        }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(spec.build())
        return signer(generator.generateKeyPair().private)
    }

    private fun authenticate(signer: Signature, answer: (Boolean) -> Unit) {
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(R.string.unlock_title))
            .setSubtitle(activity.getString(R.string.unlock_subtitle))
            .setAllowedAuthenticators(authenticators)
            .apply { if (Build.VERSION.SDK_INT < 30) setNegativeButtonText(activity.getString(android.R.string.cancel)) }
            .build()
        val current = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (!activity.isDestroyed && !activity.isFinishing) answer(result.cryptoObject?.signature === signer)
            }
            override fun onAuthenticationError(code: Int, message: CharSequence) = answer(false)
        })
        prompt = current
        current.authenticate(info, BiometricPrompt.CryptoObject(signer))
    }
}
