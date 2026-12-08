package com.example.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.engine.FixtureOcrParser
import com.example.engine.ScannedFixture
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "CameraScanner"

data class BoundCameraHandle(
  val camera: Camera,
  val previewView: PreviewView,
  val hasMultipleCameras: Boolean,
  val activeLensFacing: Int,
)

@SuppressLint("ClickableViewAccessibility")
@OptIn(ExperimentalGetImage::class)
@Composable
fun CameraScannerPreview(
  recognizer: TextRecognizer,
  knownTeams: List<String>,
  isAutoScanActive: Boolean,
  preferBackCamera: Boolean,
  retryNonce: Int,
  onCameraBound: (BoundCameraHandle) -> Unit,
  onLiveTextDetected: (String) -> Unit,
  onFixtureDetected: (ScannedFixture) -> Unit,
  onCameraError: (String) -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val previewView = remember {
    PreviewView(context).apply {
      layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
      )
      // TextureView (COMPATIBLE) renders cleanly inside Compose cards and emulators.
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
      scaleType = PreviewView.ScaleType.FILL_CENTER
    }
  }

  val latestKnownTeams by rememberUpdatedState(knownTeams)
  val latestAutoScan by rememberUpdatedState(isAutoScanActive)
  val latestOnCameraBound by rememberUpdatedState(onCameraBound)
  val latestOnLiveText by rememberUpdatedState(onLiveTextDetected)
  val latestOnFixture by rememberUpdatedState(onFixtureDetected)
  val latestOnError by rememberUpdatedState(onCameraError)

  DisposableEffect(lifecycleOwner, preferBackCamera, retryNonce) {
    val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
    val mainExecutor = ContextCompat.getMainExecutor(context)
    val analysisExecutor = Executors.newSingleThreadExecutor()
    val lastAnalyzedMs = AtomicLong(0L)
    val isFrameInFlight = AtomicBoolean(false)
    var disposed = false
    var activePreview: Preview? = null
    var activeAnalysis: ImageAnalysis? = null
    var hasBoundCamera = false

    cameraProviderFuture.addListener(
      {
        if (disposed || lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
          return@addListener
        }
        try {
          val cameraProvider = cameraProviderFuture.get()
          val hasBack = runCatching {
            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
          }.getOrDefault(false)
          val hasFront = runCatching {
            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
          }.getOrDefault(false)

          val (selector, resolvedLens) = when {
            preferBackCamera && hasBack -> CameraSelector.DEFAULT_BACK_CAMERA to CameraSelector.LENS_FACING_BACK
            !preferBackCamera && hasFront -> CameraSelector.DEFAULT_FRONT_CAMERA to CameraSelector.LENS_FACING_FRONT
            hasBack -> CameraSelector.DEFAULT_BACK_CAMERA to CameraSelector.LENS_FACING_BACK
            hasFront -> CameraSelector.DEFAULT_FRONT_CAMERA to CameraSelector.LENS_FACING_FRONT
            else -> {
              val firstInfo = cameraProvider.availableCameraInfos.firstOrNull()
              if (firstInfo != null) {
                firstInfo.cameraSelector to firstInfo.lensFacing
              } else {
                latestOnError("No camera hardware detected. Use From Photo or Paste Match below.")
                return@addListener
              }
            }
          }

          val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()

          val preview = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .build()
            .also {
              it.surfaceProvider = previewView.surfaceProvider
            }
          activePreview = preview

          val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
          activeAnalysis = imageAnalysis

          imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
            val now = System.currentTimeMillis()
            val isStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (disposed || !isStarted || !latestAutoScan || now - lastAnalyzedMs.get() < 650L || !isFrameInFlight.compareAndSet(false, true)) {
              imageProxy.close()
              return@setAnalyzer
            }
            val mediaImage = imageProxy.image
            if (mediaImage == null) {
              isFrameInFlight.set(false)
              imageProxy.close()
              return@setAnalyzer
            }
            lastAnalyzedMs.set(now)
            try {
              val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
              recognizer.process(input)
                .addOnSuccessListener(mainExecutor) { visionText ->
                  if (disposed) return@addOnSuccessListener
                  val text = visionText.text
                  if (text.isNotBlank()) {
                    latestOnLiveText(text)
                    val parsed = FixtureOcrParser.parse(text, latestKnownTeams)
                    if (parsed != null) {
                      latestOnFixture(parsed)
                    }
                  }
                }
                .addOnFailureListener { e ->
                  Log.w(TAG, "Live OCR frame failed: ${e.message}")
                }
                .addOnCompleteListener {
                  isFrameInFlight.set(false)
                  imageProxy.close()
                }
            } catch (t: Throwable) {
              Log.w(TAG, "Failed to prepare ImageProxy for ML Kit", t)
              isFrameInFlight.set(false)
              imageProxy.close()
            }
          }

          cameraProvider.unbindAll()
          val camera = try {
            cameraProvider.bindToLifecycle(
              lifecycleOwner,
              selector,
              preview,
              imageAnalysis,
            )
          } catch (twoStreamError: IllegalArgumentException) {
            Log.w(TAG, "2-stream binding unsupported; retrying Preview only", twoStreamError)
            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(
              lifecycleOwner,
              selector,
              preview,
            )
          }
          hasBoundCamera = true

          // Tap-to-focus inside viewfinder
          previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
              val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
              val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
              camera.cameraControl.startFocusAndMetering(action)
            }
            true
          }

          latestOnCameraBound(
            BoundCameraHandle(
              camera = camera,
              previewView = previewView,
              hasMultipleCameras = hasBack && hasFront,
              activeLensFacing = resolvedLens,
            )
          )
        } catch (e: Exception) {
          Log.e(TAG, "Failed to bind CameraX use cases", e)
          latestOnError(e.localizedMessage ?: "Camera preview unavailable. Try Restart Camera or From Photo.")
        }
      },
      mainExecutor,
    )

    onDispose {
      disposed = true
      previewView.setOnTouchListener(null)
      activeAnalysis?.clearAnalyzer()
      activePreview?.surfaceProvider = null
      if (hasBoundCamera && cameraProviderFuture.isDone) {
        runCatching { cameraProviderFuture.get().unbindAll() }
      }
      analysisExecutor.shutdown()
    }
  }

  AndroidView(
    factory = { previewView },
    modifier = Modifier.fillMaxSize(),
  )
}

@Composable
fun ScannerReticleOverlay(
  isLocked: Boolean,
  primaryColor: Color,
  modifier: Modifier = Modifier,
) {
  val scanTransition = rememberInfiniteTransition(label = "scannerLaser")
  val laserProgress by scanTransition.animateFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 1700, easing = LinearEasing),
      repeatMode = RepeatMode.Reverse,
    ),
    label = "laserY",
  )

  Canvas(modifier = modifier) {
    val padX = size.width * 0.10f
    val padY = size.height * 0.18f
    val left = padX
    val right = size.width - padX
    val top = padY
    val bottom = size.height - padY
    val cornerLen = 28.dp.toPx()
    val strokeW = if (isLocked) 3.5.dp.toPx() else 2.5.dp.toPx()
    val color = if (isLocked) primaryColor else Color.White.copy(alpha = 0.85f)

    if (!isLocked) {
      val laserY = top + (bottom - top) * laserProgress
      drawLine(
        color = primaryColor.copy(alpha = 0.55f),
        start = Offset(left + 12.dp.toPx(), laserY),
        end = Offset(right - 12.dp.toPx(), laserY),
        strokeWidth = 2.dp.toPx(),
        cap = StrokeCap.Round,
      )
    }

    drawLine(color, Offset(left, top), Offset(left + cornerLen, top), strokeW, StrokeCap.Round)
    drawLine(color, Offset(left, top), Offset(left, top + cornerLen), strokeW, StrokeCap.Round)
    drawLine(color, Offset(right, top), Offset(right - cornerLen, top), strokeW, StrokeCap.Round)
    drawLine(color, Offset(right, top), Offset(right, top + cornerLen), strokeW, StrokeCap.Round)
    drawLine(color, Offset(left, bottom), Offset(left + cornerLen, bottom), strokeW, StrokeCap.Round)
    drawLine(color, Offset(left, bottom), Offset(left, bottom - cornerLen), strokeW, StrokeCap.Round)
    drawLine(color, Offset(right, bottom), Offset(right - cornerLen, bottom), strokeW, StrokeCap.Round)
    drawLine(color, Offset(right, bottom), Offset(right, bottom - cornerLen), strokeW, StrokeCap.Round)
  }
}

fun captureAndScanFrame(
  handle: BoundCameraHandle?,
  recognizer: TextRecognizer,
  knownTeams: List<String>,
  onResult: (ScannedFixture?, String) -> Unit,
  onError: (String) -> Unit,
) {
  if (handle == null) {
    onError("Camera is still initializing. Wait a moment or use From Photo.")
    return
  }

  val bmp: Bitmap? = runCatching { handle.previewView.bitmap }.getOrNull()
  if (bmp == null) {
    onError("Preview frame not ready yet. Try Restart Camera, From Photo, or Paste Match.")
    return
  }

  val input = InputImage.fromBitmap(bmp, 0)
  recognizer.process(input)
    .addOnSuccessListener { visionText ->
      val raw = visionText.text
      onResult(FixtureOcrParser.parse(raw, knownTeams), raw)
    }
    .addOnFailureListener { e ->
      onError(e.localizedMessage ?: "Text recognition failed on frame.")
    }
}

fun runOcrOnUri(
  context: Context,
  uri: Uri,
  recognizer: TextRecognizer,
  knownTeams: List<String>,
  onResult: (ScannedFixture?, String) -> Unit,
  onError: (String) -> Unit,
) {
  val input = runCatching {
    InputImage.fromFilePath(context, uri)
  }.getOrElse {
    runCatching {
      context.contentResolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream)?.let { bmp -> InputImage.fromBitmap(bmp, 0) }
      }
    }.getOrNull()
  }

  if (input == null) {
    onError("Could not open selected image.")
    return
  }

  recognizer.process(input)
    .addOnSuccessListener { visionText ->
      val raw = visionText.text
      onResult(FixtureOcrParser.parse(raw, knownTeams), raw)
    }
    .addOnFailureListener { e ->
      onError(e.localizedMessage ?: "Failed to scan image.")
    }
}
