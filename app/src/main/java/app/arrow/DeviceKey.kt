package app.arrow

import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.app.Activity
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume

/** This phone's SSH key. The private half is made in secure hardware and can't leave it, not even to this app. */
object DeviceKey {
    private const val ALIAS = "arrow-ssh"
    /** One unlock covers new connections for this long. Open ones keep running. */
    private const val UNLOCK_SECONDS = 300

    enum class State { READY, LOCKED, INVALID }

    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    @Synchronized fun pair(): KeyPair {
        val private = store.getKey(ALIAS, null) as PrivateKey?
        if (private != null) return KeyPair(store.getCertificate(ALIAS).publicKey, private)
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(
                        UNLOCK_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .build())
            generateKeyPair()
        }
    }

    fun state(): State = try {
        Signature.getInstance("SHA256withECDSA").initSign(pair().private); State.READY
    } catch (_: UserNotAuthenticatedException) { State.LOCKED
    } catch (_: KeyPermanentlyInvalidatedException) { State.INVALID }

    /** Only after Android itself threw the key away, because the screen lock was removed. */
    fun replace() { store.deleteEntry(ALIAS); pair() }

    /** Asks for a fingerprint, face or the screen lock. Null when it worked, otherwise what to tell the owner. */
    suspend fun unlock(activity: Activity): String? = suspendCancellableCoroutine { done ->
        val cancel = CancellationSignal()
        done.invokeOnCancellation { cancel.cancel() }
        BiometricPrompt.Builder(activity)
            .setTitle("Unlock Arrow")
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { if (done.isActive) done.resume(null) }
                override fun onAuthenticationError(code: Int, text: CharSequence) { if (done.isActive) done.resume(text.toString()) }
            })
    }

    fun hasScreenLock(context: Context) = context.getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure
}
