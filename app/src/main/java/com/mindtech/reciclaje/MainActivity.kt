package com.mindtech.reciclaje

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mindtech.reciclaje.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        // ───────────────────────────────────────────────────────────────
        //  CAMBIA ESTA IP el día de la demo según la red WiFi.
        //  También se puede editar desde el campo de texto en la pantalla.
        // ───────────────────────────────────────────────────────────────
        private const val DEFAULT_SERVER_IP = "192.168.1.100"
        private const val SERVER_PORT = 5000
        private const val ENDPOINT = "detectar"
        private const val TIMEOUT_SECONDS = 8L

        // Intervalo mínimo entre peticiones (throttle). Sube/baja según
        // qué tan rápido responda el servidor. 400 ms ≈ 2.5 req/s como tope.
        private const val MIN_INTERVAL_MS = 400L

        // Tras cuántos fallos consecutivos mostrar el indicador "sin conexión".
        private const val FAILURE_THRESHOLD = 3

        private const val TAG = "ReciclajeApp"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    // IP cacheada de forma segura para leerla desde el hilo del analizador.
    @Volatile
    private var serverIp: String = DEFAULT_SERVER_IP

    // Control de concurrencia: solo una petición en vuelo a la vez.
    @Volatile
    private var requestInFlight = false
    private var lastSentMs = 0L

    // Contador de fallos consecutivos para el indicador de conexión.
    private var consecutiveFailures = 0

    private val httpClient = OkHttpClient.Builder()
        .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            showStatus(
                "Permiso de cámara denegado. La app no puede funcionar sin cámara.\n" +
                    "Concede el permiso en Ajustes y reinicia la app.",
                isError = true
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        binding.serverIpInput.setText(DEFAULT_SERVER_IP)
        binding.serverIpInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                serverIp = s?.toString()?.trim().orEmpty()
            }
        })

        if (hasCameraPermission()) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    // ── Cámara: Preview + ImageAnalysis en paralelo ─────────────────────

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()

                val preview = Preview.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .build()
                    .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }

                val analysis = ImageAnalysis.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(cameraExecutor, ::analyzeFrame) }

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error iniciando la cámara", e)
                showStatus("No se pudo iniciar la cámara: ${e.message}", isError = true)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Se ejecuta en el hilo de [cameraExecutor] por cada frame de la cámara.
     * Aplica throttle + control de concurrencia, convierte el frame a base64
     * y dispara la petición. El ImageProxy se cierra SIEMPRE antes de salir,
     * para no bloquear la entrega de los siguientes frames (preview fluido).
     */
    private fun analyzeFrame(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            // Descarta el frame si ya hay una petición en vuelo o si aún no
            // pasó el intervalo mínimo. No se encola nada.
            if (requestInFlight || now - lastSentMs < MIN_INTERVAL_MS) {
                return
            }
            requestInFlight = true
            lastSentMs = now

            val bitmap = imageProxyToUprightBitmap(image)
            val base64 = encodeBase64(bitmap)
            postToServer(base64, bitmap.width, bitmap.height)
        } catch (e: Exception) {
            Log.e(TAG, "Error procesando frame", e)
            requestInFlight = false
        } finally {
            image.close()
        }
    }

    /** Convierte el frame a Bitmap (CameraX maneja YUV→RGB) y lo deja derecho. */
    private fun imageProxyToUprightBitmap(image: ImageProxy): Bitmap {
        val bitmap = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun encodeBase64(bitmap: Bitmap): String {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream)
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    // ── Red ─────────────────────────────────────────────────────────────

    private fun postToServer(base64: String, srcWidth: Int, srcHeight: Int) {
        val ip = serverIp
        if (ip.isEmpty()) {
            requestInFlight = false
            return
        }
        val url = "http://$ip:$SERVER_PORT/$ENDPOINT"

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val payload = JSONObject().put("image", base64).toString()
                val body = payload.toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url(url).post(body).build()

                val responseJson = httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    resp.body?.string() ?: throw IOException("Respuesta vacía")
                }

                val parsed = parseDetections(JSONObject(responseJson), srcWidth, srcHeight)
                withContext(Dispatchers.Main) {
                    binding.overlayView.setDetections(parsed.boxes, parsed.width, parsed.height)
                    onRequestSuccess()
                }
            } catch (e: Exception) {
                // No rompemos el loop: solo registramos el fallo y seguimos.
                Log.w(TAG, "Petición fallida: ${e.message}")
                withContext(Dispatchers.Main) { onRequestFailure() }
            } finally {
                requestInFlight = false
            }
        }
    }

    private data class Parsed(val boxes: List<OverlayView.Box>, val width: Int, val height: Int)

    private fun parseDetections(json: JSONObject, srcWidth: Int, srcHeight: Int): Parsed {
        val imgW = json.optInt("image_width", srcWidth).takeIf { it > 0 } ?: srcWidth
        val imgH = json.optInt("image_height", srcHeight).takeIf { it > 0 } ?: srcHeight
        val arr = json.optJSONArray("detections") ?: JSONArray()

        val boxes = ArrayList<OverlayView.Box>(arr.length())
        for (i in 0 until arr.length()) {
            val det = arr.getJSONObject(i)
            val box = det.getJSONObject("box")
            val x = box.getDouble("x").toFloat()
            val y = box.getDouble("y").toFloat()
            val w = box.getDouble("width").toFloat()
            val h = box.getDouble("height").toFloat()

            val cls = det.optString("class", "?")
            val conf = (det.optDouble("confidence", 0.0) * 100).roundToInt()
            boxes.add(OverlayView.Box(RectF(x, y, x + w, y + h), "$cls $conf%"))
        }
        return Parsed(boxes, imgW, imgH)
    }

    // ── Indicador de conexión ───────────────────────────────────────────

    private fun onRequestSuccess() {
        consecutiveFailures = 0
        binding.connectionIndicator.visibility = View.GONE
        binding.statusText.visibility = View.GONE
    }

    private fun onRequestFailure() {
        consecutiveFailures++
        if (consecutiveFailures >= FAILURE_THRESHOLD) {
            binding.connectionIndicator.visibility = View.VISIBLE
            // Tras varios fallos limpiamos las cajas para no mostrar detecciones viejas.
            binding.overlayView.clear()
        }
    }

    private fun showStatus(message: String, isError: Boolean) {
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.text = message
        binding.statusText.setBackgroundColor(
            if (isError) Color.parseColor("#CCD32F2F") else Color.parseColor("#CC000000")
        )
    }
}
