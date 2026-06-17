package com.mindtech.reciclaje

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.math.max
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
        private const val TAG = "ReciclajeApp"
    }

    private lateinit var binding: ActivityMainBinding
    private var imageCapture: ImageCapture? = null
    private var lastDetectionCount = 0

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

        binding.serverIpInput.setText(DEFAULT_SERVER_IP)
        binding.captureButton.setOnClickListener { capturePhoto() }
        binding.retryButton.setOnClickListener { showCameraState() }

        if (hasCameraPermission()) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    // ── Cámara ──────────────────────────────────────────────────────────

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
                showCameraState()
            } catch (e: Exception) {
                Log.e(TAG, "Error iniciando la cámara", e)
                showStatus("No se pudo iniciar la cámara: ${e.message}", isError = true)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun capturePhoto() {
        val capture = imageCapture ?: run {
            showStatus("La cámara aún no está lista. Espera un momento.", isError = true)
            return
        }
        showLoading("Capturando…")

        capture.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val bitmap = imageProxyToBitmap(image)
                        sendToServer(bitmap)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error procesando la imagen capturada", e)
                        showStatusOnCamera("Error procesando la imagen: ${e.message}")
                    } finally {
                        image.close()
                    }
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Error al capturar la foto", exc)
                    showStatusOnCamera("Error al capturar la foto: ${exc.message}")
                }
            }
        )
    }

    /** Decodifica el JPEG del ImageProxy y aplica la rotación de la cámara,
     *  de modo que el bitmap resultante es el mismo que se envía al servidor
     *  y sobre el que se dibujan las cajas (coordenadas 1:1). */
    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("No se pudo decodificar la imagen")

        val rotation = image.imageInfo.rotationDegrees
        if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            bitmap = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
        }
        return bitmap
    }

    // ── Red ─────────────────────────────────────────────────────────────

    private fun sendToServer(bitmap: Bitmap) {
        val ip = binding.serverIpInput.text?.toString()?.trim().orEmpty()
        if (ip.isEmpty()) {
            showStatusOnCamera("Escribe la IP del servidor antes de capturar.")
            return
        }
        val url = "http://$ip:$SERVER_PORT/$ENDPOINT"
        showLoading("Enviando al servidor…")

        lifecycleScope.launch {
            try {
                val responseJson = withContext(Dispatchers.IO) {
                    val base64 = encodeBase64(bitmap)
                    val payload = JSONObject().put("image", base64).toString()
                    val body = payload.toRequestBody("application/json".toMediaType())
                    val request = Request.Builder().url(url).post(body).build()

                    httpClient.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("El servidor respondió HTTP ${resp.code}")
                        }
                        resp.body?.string() ?: throw IOException("Respuesta vacía del servidor")
                    }
                }

                val result = drawDetections(bitmap, JSONObject(responseJson))
                binding.resultImage.setImageBitmap(result)
                showResultState()
            } catch (e: SocketTimeoutException) {
                showStatusOnCamera("El servidor tardó más de $TIMEOUT_SECONDS s en responder (timeout). Verifica que el servidor esté activo.")
            } catch (e: InterruptedIOException) {
                showStatusOnCamera("El servidor tardó más de $TIMEOUT_SECONDS s en responder (timeout). Verifica que el servidor esté activo.")
            } catch (e: ConnectException) {
                showStatusOnCamera("No se pudo conectar al servidor. Verifica la IP y la red WiFi.")
            } catch (e: UnknownHostException) {
                showStatusOnCamera("No se pudo conectar al servidor. Verifica la IP y la red WiFi.")
            } catch (e: IOException) {
                Log.e(TAG, "Error de red", e)
                showStatusOnCamera("Error de red: ${e.message}. Verifica la IP y la red WiFi.")
            } catch (e: Exception) {
                Log.e(TAG, "Error inesperado", e)
                showStatusOnCamera("Error inesperado: ${e.message}")
            }
        }
    }

    private fun encodeBase64(bitmap: Bitmap): String {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    // ── Dibujo de detecciones ───────────────────────────────────────────

    /** Dibuja las cajas directamente sobre una copia del bitmap capturado.
     *  Las coordenadas del servidor están en píxeles de la imagen original;
     *  como dibujamos sobre esa misma imagen el mapeo es directo, pero
     *  igual escalamos por si image_width/height no coincidieran. */
    private fun drawDetections(source: Bitmap, json: JSONObject): Bitmap {
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)

        val imageWidth = json.optInt("image_width", result.width)
        val imageHeight = json.optInt("image_height", result.height)
        val scaleX = if (imageWidth > 0) result.width.toFloat() / imageWidth else 1f
        val scaleY = if (imageHeight > 0) result.height.toFloat() / imageHeight else 1f

        val detections = json.optJSONArray("detections") ?: JSONArray()
        lastDetectionCount = detections.length()

        val stroke = max(result.width / 250f, 4f)
        val textSize = max(result.width / 35f, 24f)

        val boxPaint = Paint().apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = stroke
            isAntiAlias = true
        }
        val labelBgPaint = Paint().apply {
            color = Color.parseColor("#00C853")
            style = Paint.Style.FILL
        }
        val textPaint = Paint().apply {
            color = Color.WHITE
            this.textSize = textSize
            typeface = Typeface.DEFAULT_BOLD
            isAntiAlias = true
        }

        for (i in 0 until detections.length()) {
            val det = detections.getJSONObject(i)
            val box = det.getJSONObject("box")

            val x = (box.getDouble("x") * scaleX).toFloat()
            val y = (box.getDouble("y") * scaleY).toFloat()
            val w = (box.getDouble("width") * scaleX).toFloat()
            val h = (box.getDouble("height") * scaleY).toFloat()

            canvas.drawRect(RectF(x, y, x + w, y + h), boxPaint)

            val cls = det.optString("class", "?")
            val conf = (det.optDouble("confidence", 0.0) * 100).roundToInt()
            val label = "$cls $conf%"

            val pad = textSize * 0.25f
            val labelHeight = textSize + pad * 2
            val labelWidth = textPaint.measureText(label) + pad * 2
            val labelTop = max(0f, y - labelHeight)

            canvas.drawRect(x, labelTop, x + labelWidth, labelTop + labelHeight, labelBgPaint)
            canvas.drawText(label, x + pad, labelTop + textSize + pad * 0.5f, textPaint)
        }
        return result
    }

    // ── Estados de la UI ────────────────────────────────────────────────

    private fun showCameraState() {
        binding.previewView.visibility = View.VISIBLE
        binding.resultImage.visibility = View.GONE
        binding.captureButton.visibility = View.VISIBLE
        binding.captureButton.isEnabled = true
        binding.serverIpInput.visibility = View.VISIBLE
        binding.ipLabel.visibility = View.VISIBLE
        binding.retryButton.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
        binding.statusText.visibility = View.GONE
    }

    private fun showLoading(message: String) {
        binding.progressBar.visibility = View.VISIBLE
        binding.captureButton.isEnabled = false
        showStatus(message, isError = false)
    }

    private fun showResultState() {
        binding.previewView.visibility = View.GONE
        binding.resultImage.visibility = View.VISIBLE
        binding.captureButton.visibility = View.GONE
        binding.serverIpInput.visibility = View.GONE
        binding.ipLabel.visibility = View.GONE
        binding.retryButton.visibility = View.VISIBLE
        binding.progressBar.visibility = View.GONE
        val msg = if (lastDetectionCount == 0) {
            "Sin detecciones."
        } else {
            "$lastDetectionCount detección(es)."
        }
        showStatus(msg, isError = false)
    }

    /** Vuelve a la cámara y muestra un mensaje de error visible. */
    private fun showStatusOnCamera(message: String) {
        showCameraState()
        showStatus(message, isError = true)
    }

    private fun showStatus(message: String, isError: Boolean) {
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.text = message
        binding.statusText.setBackgroundColor(
            if (isError) Color.parseColor("#CCD32F2F") else Color.parseColor("#CC000000")
        )
        if (isError) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }
}
