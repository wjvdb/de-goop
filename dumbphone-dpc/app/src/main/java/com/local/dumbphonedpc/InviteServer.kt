package com.local.dumbphonedpc

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * On-device provisioning host for "Invite friend".
 *
 * A tiny raw-socket HTTP server (no external dependencies) that serves the provisioning
 * QR page, the provisioning JSON payload, a QR code image, and the app's own APK file —
 * so a phone running de-goop can invite another phone to enroll without any computer.
 * Both phones must be on the same Wi-Fi; the host phone must stay awake while hosting.
 */
class InviteServer(context: Context, private val port: Int) {
    private val appContext = context.applicationContext

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    val url: String get() = "http://${lanIp() ?: "localhost"}:$port/"

    fun start() {
        if (running) return
        serverSocket = ServerSocket(port)
        running = true
        thread(isDaemon = true, name = "invite-http") {
            while (running) {
                val socket = try {
                    serverSocket?.accept() ?: break
                } catch (_: Exception) {
                    if (running) continue else break
                }
                try {
                    handle(socket)
                } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 10000
                val reader = s.getInputStream().bufferedReader()
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                }
                val path = requestLine.split(" ").getOrElse(1) { "/" }.substringBefore('?')
                val (status, contentType, bytes) = when (path) {
                    "/", "/index.html" -> Triple("200 OK", "text/html; charset=utf-8", indexHtml().toByteArray())
                    "/qr.png" -> {
                        val png = qrPng(provisioningPayload()) ?: return
                        Triple("200 OK", "image/png", png)
                    }
                    "/provisioning.json" -> Triple("200 OK", "application/json", provisioningPayload().toByteArray())
                    "/dumbphone-dpc.apk" -> {
                        val apk = File(appContext.applicationInfo.sourceDir)
                        Triple("200 OK", "application/octet-stream", apk.readBytes())
                    }
                    else -> Triple("404 Not Found", "text/plain", "Not found".toByteArray())
                }
                val out = s.getOutputStream()
                out.write(("HTTP/1.1 $status\r\nContent-Type: $contentType\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                out.write(bytes)
                out.flush()
            } catch (_: Exception) {}
        }
    }

    fun provisioningPayload(): String {
        val json = JSONObject()
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", ADMIN_COMPONENT)
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION", "http://${lanIp() ?: "localhost"}:$port/dumbphone-dpc.apk")
        json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM", signatureChecksum(appContext) ?: "")
        json.put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", true)
        // QR enrollment is a device-setup step; Android 10 phones refuse QR-based
        // enrollment unless this flag is set. Keep it.
        json.put("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", true)
        return json.toString()
    }

    fun qrBitmap(size: Int = 512): Bitmap? {
        val png = qrPng(provisioningPayload(), size) ?: return null
        return android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
    }

    private fun indexHtml(): String = """
        <html><head><meta name="viewport" content="width=device-width, initial-scale=1">
        <title>de-goop — Invite friend</title></head>
        <body style="font-family:sans-serif;max-width:30em;margin:2em auto;text-align:center">
        <h2>de-goop — Invite friend</h2>
        <p>On the other phone: factory reset, tap the welcome title 6 times,
        connect to this Wi-Fi, then scan this QR code.</p>
        <p><img src="/qr.png" width="280" alt="Provisioning QR code"></p>
        <p><a href="/dumbphone-dpc.apk">Download de-goop app directly</a><br>
        <a href="/provisioning.json">Provisioning JSON payload</a></p>
        </body></html>
    """.trimIndent()

    companion object {
        const val ADMIN_COMPONENT = "com.local.dumbphonedpc/com.local.dumbphonedpc.DumbphoneDeviceAdminReceiver"

        fun lanIp(): String? {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                while (interfaces.hasMoreElements()) {
                    val intf = interfaces.nextElement()
                    if (intf.isLoopback || !intf.isUp) continue
                    val addrs = intf.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {}
            return null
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
}
