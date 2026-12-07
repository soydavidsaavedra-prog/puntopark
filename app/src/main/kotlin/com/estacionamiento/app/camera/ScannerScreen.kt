package com.estacionamiento.app.camera

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.estacionamiento.app.ui.components.MessageCard
import com.estacionamiento.app.ui.components.ScreenScaffold
import com.estacionamiento.domain.plate.PlateCandidates
import com.estacionamiento.domain.plate.PlateVotes
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ScanMode { QR, PLATE }

private const val TAG = "Escaner"

/**
 * Escáner con cámara trasera. Todo el reconocimiento es local (modelos de
 * ML Kit incluidos en el APK): no se envían imágenes ni matrículas a internet.
 * - QR: devuelve el primer QR leído.
 * - Matrícula: cuando una lectura se repite en varios fotogramas (o el operador
 *   pulsa «Capturar imagen»), la imagen se congela en pantalla junto a los
 *   candidatos para comparar. El operador elige uno (y lo puede corregir
 *   después en el formulario) o vuelve a capturar. La imagen congelada solo
 *   existe en memoria y se descarta al salir: nunca se guarda.
 */
@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScannerScreen(mode: ScanMode, onResult: (String) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    val candidates = remember { mutableStateListOf<String>() }
    val currentOnResult by rememberUpdatedState(onResult)
    val previewView = remember { PreviewView(context) }
    val votes = remember { PlateVotes() }
    val paused = remember { AtomicBoolean(false) }
    var frozen by remember { mutableStateOf<ImageBitmap?>(null) }

    fun freeze() {
        if (frozen != null) return
        paused.set(true)
        frozen = previewView.bitmap?.asImageBitmap()
        if (frozen == null) paused.set(false) // la vista previa aún no tiene imagen
    }

    fun retry() {
        frozen = null
        votes.clear()
        candidates.clear()
        paused.set(false)
    }

    fun choose(plate: String) {
        frozen = null
        currentOnResult(plate)
    }

    ScreenScaffold(title = if (mode == ScanMode.QR) "Escanear QR" else "Leer patente", onBack = onCancel) {
        when {
            granted -> {
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
                    CameraPreview(
                        mode = mode,
                        previewView = previewView,
                        votes = votes,
                        paused = paused,
                        onQr = { currentOnResult(it) },
                        onPlateCandidates = { list ->
                            if (frozen == null) {
                                candidates.clear(); candidates.addAll(list)
                                if (votes.leaderVotes() >= FREEZE_AFTER_VOTES) freeze()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
                    )
                    frozen?.let { image ->
                        Image(
                            bitmap = image,
                            contentDescription = "Imagen congelada de la patente",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
                        )
                    }
                }
                if (mode == ScanMode.QR) {
                    Text("Apunta al QR del ticket.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    if (frozen == null) {
                        Text("Apunta a la patente. La imagen se congela al obtener una lectura estable.", style = MaterialTheme.typography.bodyMedium)
                        if (candidates.isEmpty()) Text("Buscando…", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("Compara con la imagen y toca la patente correcta:", style = MaterialTheme.typography.bodyMedium)
                        if (candidates.isEmpty()) Text("No hubo lecturas: vuelve a capturar o escríbela a mano.", style = MaterialTheme.typography.bodySmall)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        candidates.forEach { c ->
                            AssistChip(onClick = { choose(c) }, label = {
                                Text(c, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
                            })
                        }
                    }
                    if (frozen == null) {
                        Button(onClick = { freeze() }, modifier = Modifier.fillMaxWidth()) { Text("Capturar imagen") }
                    } else {
                        Button(onClick = { retry() }, modifier = Modifier.fillMaxWidth()) { Text("Volver a capturar") }
                    }
                    MessageCard("La lectura automática puede fallar: revisa la patente antes de registrar. La imagen no se guarda.")
                }
            }
            denied -> {
                MessageCard("Sin permiso de cámara no se puede escanear. Puedes escribir el dato a mano.", isError = true)
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }, modifier = Modifier.fillMaxWidth()) { Text("Volver a pedir permiso") }
            }
            else -> Text("Solicitando permiso de cámara…")
        }
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Escribir a mano") }
    }
}

/** Fotogramas en que debe repetirse la misma lectura para congelar la imagen. */
private const val FREEZE_AFTER_VOTES = 3

@Composable
private fun CameraPreview(
    mode: ScanMode,
    previewView: PreviewView,
    votes: PlateVotes,
    paused: AtomicBoolean,
    onQr: (String) -> Unit,
    onPlateCandidates: (List<String>) -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val delivered = remember { AtomicBoolean(false) }
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }

    DisposableEffect(mode) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val barcodeScanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        )
        val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        var lastRun = 0L

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor) { proxy ->
            val now = System.currentTimeMillis()
            if (delivered.get() || paused.get() || now - lastRun < 250) { proxy.close(); return@setAnalyzer }
            lastRun = now
            analyze(proxy, mode, barcodeScanner, textRecognizer,
                onQr = { raw ->
                    if (delivered.compareAndSet(false, true)) mainExecutor.execute { onQr(raw) }
                },
                onLines = { lines ->
                    mainExecutor.execute {
                        // En el hilo principal, para no sumar lecturas después de congelar.
                        if (!paused.get()) {
                            votes.add(PlateCandidates.fromLines(lines))
                            onPlateCandidates(votes.ranking())
                        }
                    }
                },
            )
        }

        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo iniciar la cámara", e)
            }
        }, mainExecutor)

        onDispose {
            runCatching { providerFuture.get().unbindAll() }
            analysis.clearAnalyzer()
            barcodeScanner.close()
            textRecognizer.close()
        }
    }
    DisposableEffect(Unit) { onDispose { executor.shutdown() } }

    AndroidView(factory = { previewView }, modifier = modifier)
}

@androidx.annotation.OptIn(ExperimentalGetImage::class)
private fun analyze(
    proxy: ImageProxy,
    mode: ScanMode,
    barcodeScanner: com.google.mlkit.vision.barcode.BarcodeScanner,
    textRecognizer: com.google.mlkit.vision.text.TextRecognizer,
    onQr: (String) -> Unit,
    onLines: (List<String>) -> Unit,
) {
    val media = proxy.image
    if (media == null) { proxy.close(); return }
    val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
    when (mode) {
        ScanMode.QR -> barcodeScanner.process(image)
            .addOnSuccessListener { codes -> codes.firstNotNullOfOrNull { it.rawValue }?.let(onQr) }
            .addOnFailureListener { Log.w(TAG, "Fallo al leer QR", it) }
            .addOnCompleteListener { proxy.close() }
        ScanMode.PLATE -> textRecognizer.process(image)
            .addOnSuccessListener { text -> onLines(text.textBlocks.flatMap { b -> b.lines.map { it.text } }) }
            .addOnFailureListener { Log.w(TAG, "Fallo de OCR", it) }
            .addOnCompleteListener { proxy.close() }
    }
}
