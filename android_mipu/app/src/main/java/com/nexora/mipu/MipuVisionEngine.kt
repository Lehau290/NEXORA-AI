package com.nexora.mipu

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Gemini Multimodal Vision Engine for Mipu AI (Realme C53 & Xiaomi Redmi Pad 2 9.7):
 * - Screen Vision ("Mipu nhìn màn hình giúp tôi"): captures live screen via MipuAutoOpenService (Android 11+)
 *   and sends to Gemini Flash Vision to solve homework, translate English, summarize articles, or explain UI!
 * - Camera Vision ("Mipu chụp ảnh xem đây là gì"): hands-free Camera2 rear camera auto-capture -> Gemini Vision!
 */
class MipuVisionEngine(private val context: Context) {

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    /** Capture screen silently & analyze via Gemini Multimodal Vision! */
    fun analyzeCurrentScreen(userQuestion: String, apiKey: String): String {
        if (!MipuAutoOpenService.isRunning()) {
            return "Chủ nhân bấm nút Cấp Đủ Quyền Tự Động rồi bật Trợ năng Mipu để em nhìn thấy màn hình giúp chủ nhân nhé!"
        }
        val b64 = MipuAutoOpenService.captureScreenJpegBase64()
            ?: return "Em chưa chụp được màn hình lúc này (cần Android 11 trở lên và đã bật Trợ năng Mipu nha chủ nhân!)."
        val prompt = buildString {
            append("Bạn là Mipu — trợ lý giọng nói tiếng Việt dễ thương, thông minh. ")
            append("Đây là ảnh chụp màn hình điện thoại chủ nhân đang xem. ")
            append("Yêu cầu của chủ nhân: \"$userQuestion\". ")
            append("Hãy quan sát thật kỹ chữ, hình ảnh, đề bài hoặc thông tin trên màn hình rồi trả lời THẬT CHÍNH XÁC, rõ ràng, ngắn gọn trong 2 đến 4 câu văn nói tự nhiên (không dùng ký hiệu markdown hay gạch đầu dòng), cuối câu hỏi nhẹ 1 câu xem chủ nhân có cần giải thích kỹ hơn không.")
        }
        return callGeminiVision(b64, prompt, apiKey)
    }

    /** Hands-free rear Camera2 photo capture & Gemini Multimodal Vision analysis! */
    fun captureCameraAndAnalyze(userQuestion: String, apiKey: String): String {
        if (!hasCameraPermission()) {
            return "Em chưa được cấp quyền Camera để chụp ảnh ạ. Chủ nhân mở app Mipu AI bấm nút Cấp Đủ Quyền Tự Động để bật quyền Camera giúp em nhé!"
        }
        val b64 = captureRearCameraJpegBase64()
            ?: return "Em chưa chụp được ảnh từ camera sau lúc này, chủ nhân kiểm tra xem có app nào đang dùng camera không nhé!"
        val prompt = buildString {
            append("Bạn là Mipu — trợ lý giọng nói tiếng Việt dễ thương, thông minh. ")
            append("Đây là bức ảnh vừa chụp từ camera sau điện thoại của chủ nhân. ")
            append("Chủ nhân hỏi: \"$userQuestion\". ")
            append("Hãy nhận diện chính xác đồ vật, món ăn, bài tập, chữ viết hoặc khung cảnh trong ảnh rồi trả lời thật chính xác, dễ hiểu, tự nhiên trong 2 đến 4 câu văn nói (không markdown), và hỏi nhẹ 1 câu nối tiếp thật dễ thương.")
        }
        return callGeminiVision(b64, prompt, apiKey)
    }

    @SuppressLint("MissingPermission")
    private fun captureRearCameraJpegBase64(): String? {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backId = try {
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull()
        } catch (_: Exception) { null } ?: return null

        val thread = HandlerThread("MipuVisionCam").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2)
        val captureLatch = CountDownLatch(1)
        var capturedBytes: ByteArray? = null
        var openedCam: CameraDevice? = null

        reader.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Exception) { null }
            if (img != null) {
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    if (capturedBytes == null && bytes.size > 1000) {
                        capturedBytes = bytes
                        captureLatch.countDown()
                    }
                } catch (_: Exception) {
                } finally {
                    try { img.close() } catch (_: Exception) {}
                }
            }
        }, handler)

        try {
            val openLatch = CountDownLatch(1)
            cm.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openedCam = camera
                    openLatch.countDown()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    try { camera.close() } catch (_: Exception) {}
                    openLatch.countDown()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    try { camera.close() } catch (_: Exception) {}
                    openLatch.countDown()
                }
            }, handler)

            if (!openLatch.await(3000, TimeUnit.MILLISECONDS)) return null
            val cam = openedCam ?: return null

            val sessionLatch = CountDownLatch(1)
            var activeSession: CameraCaptureSession? = null
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    activeSession = session
                    sessionLatch.countDown()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    sessionLatch.countDown()
                }
            }, handler)

            if (!sessionLatch.await(3000, TimeUnit.MILLISECONDS)) return null
            val sess = activeSession ?: return null

            // Brief auto-exposure/focus warm-up frame then crisp still capture
            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
            Thread.sleep(450)
            sess.capture(req, null, handler)
            captureLatch.await(3500, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            try { openedCam?.close() } catch (_: Exception) {}
            try { reader.close() } catch (_: Exception) {}
            try { thread.quitSafely() } catch (_: Exception) {}
        }

        val raw = capturedBytes ?: return null
        return try {
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return Base64.encodeToString(raw, Base64.NO_WRAP)
            val maxSide = 1024
            val scaled = if (bmp.width > maxSide || bmp.height > maxSide) {
                val ratio = maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
            } else bmp
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 74, out)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            Base64.encodeToString(raw, Base64.NO_WRAP)
        }
    }

    private fun callGeminiVision(jpegBase64: String, prompt: String, apiKey: String): String {
        if (apiKey.length < 20) {
            return "Để em nhìn màn hình và camera siêu nhanh không cần server, chủ nhân dán mã GEMINI API Key vào nút 0-Server Key trong Mipu AI giúp em nhé!"
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().apply {
                    put(JSONObject().put("text", prompt))
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", jpegBase64)
                    }))
                })
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.45)
                put("maxOutputTokens", 280)
            })
        }.toString()

        val models = listOf("gemini-flash-latest", "gemini-flash-lite-latest", "gemini-2.5-flash")
        for (model in models) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${URLEncoder.encode(apiKey, "UTF-8")}")
                val c = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 20000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn = c
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode != 200) continue
                val body = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }
                val parts = JSONObject(body).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    sb.append(parts.getJSONObject(i).optString("text", ""))
                }
                val ans = sb.toString().trim()
                if (ans.isNotEmpty()) return ans
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return "Em chưa gửi được ảnh lên hệ thống Gemini Vision lúc này, chủ nhân kiểm tra mạng giúp em nhé!"
    }
}
