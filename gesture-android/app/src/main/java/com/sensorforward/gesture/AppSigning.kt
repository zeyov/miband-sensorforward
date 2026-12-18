package com.sensorforward.gesture

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/** Reads the signing certificate SHA-256 of this APK for display / diagnostics. */
object AppSigning {
    fun certSha256(context: Context): String? {
        return try {
            val pm = context.packageManager
            val pkg = context.packageName
            val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo
                val signers = si?.apkContentsSigners ?: si?.signingCertificateHistory
                signers?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            }
            certBytes?.let { bytes ->
                MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { b -> "%02x".format(b) }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun shortFingerprint(context: Context, chars: Int = 16): String =
        certSha256(context)?.take(chars)?.uppercase() ?: "未知"
}
