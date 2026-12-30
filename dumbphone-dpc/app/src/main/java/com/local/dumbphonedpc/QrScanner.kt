package com.local.dumbphonedpc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceView
import com.google.zxing.MultiFormatReader
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal QR scanner built on the Camera2 API — renders a preview and de-codes
 * each frame with ZXing. No external dependencies.
 */
class QrScanner(
    private val activity: Activity,
    private val surfaceView: SurfaceView,
    private val onScan: (String) -> Unit,
) {
    private val active = AtomicBoolean(false)
    private val decoded = AtomicBoolean(false)

    private var camera: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callback = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(holder: android.view.SurfaceHolder) {
            openCamera(holder.surface)
        }
        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, w: Int, h: Int) {}
        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = closeAll()
    }

    fun isPermissionGranted(): Boolean =
        activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (active.getAndSet(true)) return
        val existing = surfaceView.holder.surface
        if (existing != null) {
            openCamera(existing)
        } else {
            surfaceView.holder.addCallback(callback)
        }
    }

    fun stop() {
        active.set(false)
        closeAll()
    }

    /** Allow the scanner to decode again — used after a successful part scan. */
    fun resetScanLatch() {
        if (active.get()) decoded.set(false)
    }

    private fun openCamera(surface: Surface) {
        if (!active.get()) return
        val manager = activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val ids = manager.cameraIdList
        val id = ids.firstOrNull() ?: return
        val characteristics = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return
        val map: StreamConfigurationMap = characteristics.get(
            android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: return
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)
        val size = sizes.firstOrNull { it.width <= 1280 && it.width >= 640 }
            ?: sizes.firstOrNull() ?: return

        imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        imageReader?.setOnImageAvailableListener({ r -> decodeLatest(r) }, mainHandler)

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!active.get()) { device.close(); return }
                camera = device
                try {
                    device.createCaptureSession(
                        listOf(surface, imageReader!!.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                configureRequest(device, surface)
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) = closeAll()
                        },
                        mainHandler
                    )
                } catch (_: Exception) { closeAll() }
            }
            override fun onDisconnected(device: CameraDevice) = closeAll()
            override fun onError(device: CameraDevice, error: Int) = closeAll()
        }, mainHandler)
    }

    private fun configureRequest(device: CameraDevice, surface: Surface) {
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.addTarget(imageReader!!.surface)
            captureSession?.setRepeatingRequest(builder.build(), null, mainHandler)
        } catch (_: Exception) { closeAll() }
    }

    private fun decodeLatest(reader: ImageReader) {
        if (decoded.get() || !active.get()) return
        try {
            val image = reader.acquireLatestImage() ?: return
            val plane = image.planes[0]
            val buffer = plane.buffer
            val src = ByteArray(buffer.remaining())
            buffer.get(src)
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height
            val pixels = ByteArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    pixels[y * w + x] = src[y * rowStride + x * pixelStride]
                }
            }
            image.close()

            val source = PlanarYUVLuminanceSource(pixels, w, h, 0, 0, w, h, false)
            val binarizer = HybridBinarizer(source)
            val binary = BinaryBitmap(binarizer)
            val result = MultiFormatReader().decode(binary)
            decoded.set(true)
            onScan(result.text)
        } catch (_: Exception) {
            // Keep scanning — frames without a scannable code are expected.
        }
    }

    private fun closeAll() {
        decoded.set(true)
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { camera?.close() } catch (_: Exception) {}
        camera = null
        try { surfaceView.holder.removeCallback(callback) } catch (_: Exception) {}
    }
}
