package com.example.exambrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView

/**
 * Pratinjau satu kamera (depan ATAU belakang) ke sebuah TextureView memakai Camera2.
 * Kebanyakan HP tidak bisa menyalakan dua kamera sekaligus, jadi ganti kamera = tutup yang lama, buka yang baru.
 *
 * onState(true)  : kamera berhasil menyala
 * onState(false) : kamera gagal dibuka / terputus (tidak dipanggil saat stop() disengaja)
 */
class CameraPreview(
    context: Context,
    private val onState: (Boolean) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var textureView: TextureView? = null

    var facing: Int = CameraCharacteristics.LENS_FACING_FRONT
        private set

    @Volatile
    private var wanted = false

    @Volatile
    var isOpen = false
        private set

    companion object {
        fun hasCamera(context: Context, facing: Int): Boolean {
            val m = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return try {
                m.cameraIdList.any { m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
            } catch (e: Exception) {
                false
            }
        }
    }

    fun start(view: TextureView, facing: Int) {
        stopInternal()
        this.facing = facing
        this.textureView = view
        wanted = true
        // kamera depan di-mirror supaya seperti cermin
        view.scaleX = if (facing == CameraCharacteristics.LENS_FACING_FRONT) -1f else 1f
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                if (wanted) open()
            }

            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (view.isAvailable) open()
    }

    fun stop() {
        wanted = false
        stopInternal()
    }

    private fun stopInternal() {
        isOpen = false
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            device?.close()
        } catch (_: Exception) {
        }
        session = null
        device = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun report(ok: Boolean) {
        isOpen = ok
        main.post { if (wanted) onState(ok) }
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        val id = try {
            manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            }
        } catch (e: Exception) {
            null
        }
        if (id == null) {
            report(false)
            return
        }
        val t = HandlerThread("camera").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    startSession(camera, id)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                    report(false)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    report(false)
                }
            }, h)
        } catch (e: Exception) {
            report(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(camera: CameraDevice, id: String) {
        try {
            val tex = textureView?.surfaceTexture ?: run { report(false); return }
            val size = pickSize(id)
            tex.setDefaultBufferSize(size.width, size.height)
            val surface = Surface(tex)
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        s.setRepeatingRequest(req.build(), null, handler)
                        report(true)
                    } catch (e: Exception) {
                        report(false)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    report(false)
                }
            }, handler)
        } catch (e: Exception) {
            report(false)
        }
    }

    /** Ambil ukuran 4:3 yang kecil supaya ringan, fallback ke ukuran pertama yang ada. */
    private fun pickSize(id: String): Size {
        val map = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(640, 480)
        return sizes.filter { it.width * 3 == it.height * 4 && it.width >= 480 }
            .minByOrNull { it.width }
            ?: sizes.first()
    }
}
