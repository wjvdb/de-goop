package com.local.dumbphonedpc

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * QR for the public "invite friend" flow.
 *
 * Renders the provisioning payload that points at the GitHub release — no local
 * server, port, or LAN address involved. The other phone scans the QR (or opens
 * the public page); it will need internet to download the app.
 */
object InviteQr {
    const val PUBLIC_PAGE_URL = "https://wjvdb.github.io/de-goop/"
    const val RELEASE_URL = "https://github.com/wjvdb/de-goop/releases/latest/download/dumbphone-dpc.apk"
    const val ADMIN_COMPONENT = "com.local.dumbphonedpc/com.local.dumbphonedpc.DumbphoneDeviceAdminReceiver"

    fun payload(checksum: String?): String {
        val json = JSONObject()
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", ADMIN_COMPONENT)
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION", RELEASE_URL)
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM", checksum ?: "")
        json.put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", true)
        // QR enrollment is a device-setup step; Android 10 phones refuse QR-based
        // enrollment unless this flag is set. Keep it.
        json.put("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", true)
        return json.toString()
    }

    fun signatureChecksum(context: Context): String? {
        return try {
            val pm = context.packageManager
            val cert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners?.firstOrNull()
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
            } ?: return null
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
            Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP).trimEnd('=')
        } catch (_: Exception) {
            null
        }
    }

    fun qrBitmap(payload: String, size: Int = 512): Bitmap? {
        val png = qrPng(payload, size) ?: return null
        return android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
    }

    fun qrPng(payload: String, size: Int = 512): ByteArray? {
        return try {
            val matrix = com.google.zxing.qrcode.QRCodeWriter()
                .encode(payload, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }
}
