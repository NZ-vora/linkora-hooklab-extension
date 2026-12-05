package dev.nzvora.linkora.extension.hooklab

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Binder
import android.os.Build
import android.os.Process
import java.security.MessageDigest

object LinkoraHostVerifier {
    private val debugHostPackages = setOf("top.linkora.mobile", "top.linkora.mobile.pccontrolqa")

    fun enforce(context: Context) {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) throw SecurityException("Provider calls require a separate host UID.")
        val callers = context.packageManager.getPackagesForUid(uid).orEmpty()
        if (callers.isEmpty()) throw SecurityException("Caller package could not be resolved.")
        val pins = context.getString(R.string.linkora_host_signer_sha256)
            .split(',').map(String::trim).filter(String::isNotEmpty).map(String::lowercase).toSet()
        val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (pins.isEmpty()) {
            if (!debuggable || callers.none(debugHostPackages::contains)) {
                throw SecurityException("Release builds require a Linkora host signer pin.")
            }
            return
        }
        if (callers.none { name -> signatures(context.packageManager, name).any { it.sha256() in pins } }) {
            throw SecurityException("Linkora host signing certificate does not match.")
        }
    }

    @Suppress("DEPRECATION")
    private fun signatures(manager: PackageManager, packageName: String): List<Signature> {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return info.signatures.orEmpty().toList()
        val signing = info.signingInfo ?: return emptyList()
        return if (signing.hasMultipleSigners()) {
            signing.apkContentsSigners.toList()
        } else {
            signing.signingCertificateHistory.toList()
        }
    }

    private fun Signature.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray()).joinToString("") { "%02x".format(it) }
}
