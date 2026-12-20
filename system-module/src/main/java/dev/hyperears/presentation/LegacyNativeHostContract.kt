package dev.hyperears.presentation

import android.content.Context
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Legacy Xiaomi native popup/island/detail-notification ABI contract for early HyperOS 3 builds
 * (SDK 35 and early SDK 36 such as OS3.0.30.0) that predate Xiaomi's built-in AirPods module.
 */
internal object LegacyNativeHostContract {
    const val HOST_SHA256 = "5d6945fbbed73be58ad0408097fc10bb1266083f8ad79fe1baa3ab88f5145a72"
    const val PLUGIN_SHA256 = "d817a82f933951b21413b5c4477bddc636766e154d580bda7941af97adc69a3b"
    const val HOST_SHA256_OS3_SDK36 = "2d305e4af27b8bbf98b87ad9999ecb78e659d583dc2be94ca79e7c1c19ea9379"
    const val PLUGIN_SHA256_OS3_SDK36 = "ca3e362736dbac5c1963cb73e64d9288398389fa754fede375256ac3badc9747"

    data class AuditedHost(val sdk: Int, val version: Long, val sha256: String)

    private val AUDITED_HOSTS = listOf(
        AuditedHost(35, 35L, HOST_SHA256),
        AuditedHost(36, 36L, HOST_SHA256_OS3_SDK36),
    )

    fun isCandidateVersion(sdk: Int, version: Long): Boolean =
        (sdk == 35 && version == 35L) || (sdk == 36 && version == 36L)

    @Suppress("DEPRECATION")
    fun isCandidate(context: Context): Boolean {
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(-1L)
        return isCandidateVersion(Build.VERSION.SDK_INT, version)
    }

    /** Runs only on the host resolver worker, never on a rendering or protocol hot path. */
    data class Verification(
        val verified: Boolean,
        val candidate: Boolean = false,
        val digest: String? = null,
    )

    @Suppress("DEPRECATION")
    fun inspect(context: Context): Verification {
        val sdk = Build.VERSION.SDK_INT
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(-1L)
        if (!isCandidateVersion(sdk, version)) return Verification(verified = false, candidate = false)
        val digest = runCatching { sha256(File(context.applicationInfo.sourceDir)) }.getOrNull()
        return Verification(
            verified = digest != null && isVerified(sdk, version, digest),
            candidate = true,
            digest = digest,
        )
    }

    fun isVerified(sdk: Int, version: Long, digest: String): Boolean =
        AUDITED_HOSTS.any { it.sdk == sdk && it.version == version && it.sha256.equals(digest, ignoreCase = true) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
