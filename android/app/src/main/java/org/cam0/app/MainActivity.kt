// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * MVP camera screen: CameraX drives a live preview (PreviewView), still
 * capture (ImageCapture), and pinch driven zoom the GuiLiteOverlayView
 * layered on top draws the shutter + gallery buttons and reports taps
 * back via NativeBridge's listeners. Captured photos are JPEG encoded
 * and saved into a single folder the user picks once via the system's
 * folder picker (Storage Access Framework tree) no broad storage
 * permission is ever requested as it doesnt need it and would be beyond stupid to ask.
 */
class MainActivity : ComponentActivity() {

    private data class CameraBindConfig(
        val signature: String,
        val facing: Int,
        val captureMode: Int,
        val captureJpeg: Int,
        val aspect: Int,
        val exposureEv: Float,
        val zoomStart: Float
    )

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: CameraOverlayView
    private lateinit var processingIndicator: TextView
    private lateinit var processingProgress: ProgressBar
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var photoProcessingExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    // true while a bind is running, so onCreate/onResume and
    // the permission result dont all queue the same bind. a failed bind
    // clears it so next resume can try again
    private var cameraStartRequested = false
    private var flashAvailable = false

    // rebind only when a bind time setting really changed. colour
    // and flash are cheap, handled elsewhere
    private var cameraConfigSignature: String? = null

    // Counts photos that have been captured but not yet fully saved
    // Atomic since it's touched from both the UI thread and photoProcessingExecutor worker threads.
    private val activeProcessingJobs = AtomicInteger(0)

    // Held between "capture finished" and "we've confirmed a save
    // folder is available" covers both the normal case
    // and the first run / permission lost case.
    private var pendingCaptureBitmap: Bitmap? = null
    private var pendingCaptureId: String? = null

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, R.string.camera_permission_required, Toast.LENGTH_LONG).show()
            }
        }

    private val openFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
            if (treeUri != null) {
                PhotoStore.persist(this, treeUri)
                val bitmap = pendingCaptureBitmap
                val id = pendingCaptureId
                if (bitmap != null && id != null) {
                    pendingCaptureBitmap = null
                    pendingCaptureId = null
                    saveBitmapFromUiThread(bitmap, id)
                }
                // Now that a folder actually exists also clean up
                // anything staged from a previous run that never made it
                // to a final save excluding the one just dispatched
                // above, which is still staged and would otherwise get
                // picked up and saved a second time here which we dont want.
                recoverPendingCaptures(excludeId = id)
            } else {
                Toast.makeText(this, R.string.folder_required, Toast.LENGTH_LONG).show()
                val hadPendingCapture = pendingCaptureId != null
                pendingCaptureBitmap?.recycle()
                pendingCaptureBitmap = null
                // Deliberately NOT removed from PendingCaptureStore, the
                // raw capture stays staged so it can be retried once a
                // folder is eventually chosen, only the decoded/enhanced
                // in memory bitmap above is thrown away.
                pendingCaptureId = null
                NativeBridge.setShutterEnabled(true)
                // no job to close if this was just the startup picker,
                // dont end one that never began
                if (hadPendingCapture) endProcessingJob()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.preview_view)
        overlayView = findViewById(R.id.overlay_view)
        processingIndicator = findViewById(R.id.processing_indicator)
        processingProgress = findViewById(R.id.processing_progress)
        cameraExecutor = Executors.newSingleThreadExecutor()
        // Single thread, deliberately each photo's pipeline can peak
        // at ~3 full resolution buffers at once running two of those
        // concurrently doubles that peak, which when i was testing
        // burst of shots constantly lead to OutOfMemoryError retries that looked like the app
        // freezing. One at a time is somewhat lower throughput on a
        // burst of shots, but still fully decoupled from the shutter
        // itself, so the button never locks up waiting for this queue to drain.
        photoProcessingExecutor = Executors.newSingleThreadExecutor()

        // compatible mode backs the preview with a TextureView instead
        // of a SurfaceView, which is what makes the hardware layer
        // colour filter actually affect it a plain SurfaceView
        // composites outside the normal view hierarchy and ignores it.
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        ConfigStore.ensureInitialized(this)
        applyPreviewColourAdjustments()

        NativeBridge.shutterListener = { onShutterTapped() }
        NativeBridge.galleryListener = { openGallery() }
        NativeBridge.settingsListener = { openSettings() }
        NativeBridge.flashListener = { onFlashTapped() }
        overlayView.onPinchZoom = { scaleFactor -> onPinchZoom(scaleFactor) }
        overlayView.onTapToFocus = { x, y -> onTapToFocus(x, y) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }

        if (PhotoStore.savedTreeUri(this) == null) {
            promptForSaveFolder()
        } else {
            recoverPendingCaptures()
        }
    }

    /**
     * Picks up any captures that got staged but never reached a final save
     * typically because the app process was killed somewhere between
     * "shutter tapped" and "written to the chosen folder". 
     * Each recovered id re enters the exact same decode/adjust/enhance/save
     * pipeline a fresh capture uses.
     */
    private fun recoverPendingCaptures(excludeId: String? = null) {
        if (PhotoStore.savedTreeUri(this) == null) return
        for (id in PendingCaptureStore.listPendingIds(this)) {
            if (id == excludeId) continue
            beginProcessingJob()
            photoProcessingExecutor.execute { processAndSaveCapture(id) }
        }
    }

    /**
     * Explains why a folder picker is about to open before actually
     * opening it jumping straight to the system picker with no
     * context is confusing ("why is this asking me to pick a folder?").
     * Not cancelable Cam0 can't save or load anything without a
     * folder, so there's no meaningful way to dismiss this other than
     * picking one or just deleting the app.
     */
    private fun promptForSaveFolder() {
        AlertDialog.Builder(this)
            .setTitle(R.string.folder_setup_title)
            .setMessage(R.string.folder_setup_message)
            .setPositiveButton(R.string.continue_button) { _, _ -> openFolderLauncher.launch(null) }
            .setCancelable(false)
            .show()
    }

    /** Reapplied on every resume so a change made in Settings shows up the moment you return here. */
    override fun onResume() {
        super.onResume()
        ConfigStore.ensureInitialized(this)
        val signature = currentCameraConfigSignature()
        val permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (camera != null && cameraConfigSignature != signature) {
            startCamera()
        } else if (camera == null && !cameraStartRequested && permissionGranted) {
            startCamera() // try again after a bind failure
        }
        applyPreviewColourAdjustments()
        applyFlashModeFromConfig()
    }

    private fun applyPreviewColourAdjustments() {
        // pipeline 0 skips the tone pipeline in preview and capture
        // the cheap colour matrix still applies so preview stays useful
        val sCurveStrength = if (ConfigStore.isPipelineEnabled(this)) {
            ConfigStore.getSCurveStrength(this)
        } else {
            0f
        }
        ColourAdjustments.applyToView(
            previewView,
            LinearAdjustments.from(this),
            sCurveStrength
        )
    }

    /** bind time settings only, colour and flash get reapplied cheap */
    private fun snapshotCameraConfig(): CameraBindConfig {
        val facing = ConfigStore.getCameraFacing(this)
        val captureMode = ConfigStore.getCaptureMode(this)
        val captureJpeg = ConfigStore.getCaptureJpeg(this)
        val aspect = ConfigStore.getAspect(this)
        val exposureEv = ConfigStore.getExposureEv(this)
        val zoomStart = ConfigStore.getZoomStart(this)
        val signature = listOf(
            ConfigStore.getActiveProfile(this),
            facing,
            captureMode,
            captureJpeg,
            aspect,
            exposureEv,
            zoomStart
        ).joinToString("|")
        return CameraBindConfig(signature, facing, captureMode, captureJpeg, aspect, exposureEv, zoomStart)
    }

    private fun currentCameraConfigSignature(): String = snapshotCameraConfig().signature

    // our profile numbers are not CameraX constants
    private fun toCameraFlashMode(configMode: Int): Int = when (configMode) {
        1 -> ImageCapture.FLASH_MODE_AUTO
        2 -> ImageCapture.FLASH_MODE_ON
        else -> ImageCapture.FLASH_MODE_OFF
    }

    private fun applyFlashModeFromConfig() {
        val mode = ConfigStore.getFlashMode(this)
        NativeBridge.setFlashMode(mode)
        // no flash unit means off locally, saved config stays alone
        val cameraMode = if (flashAvailable) toCameraFlashMode(mode) else ImageCapture.FLASH_MODE_OFF
        imageCapture?.setFlashMode(cameraMode)
    }

    private fun onFlashTapped() {
        if (!flashAvailable) return
        // no profile left means 0 is fallback and cant hold
        // image values, so make one on this tap
        // otherwise the bolt just sits there doing nothing
        if (ConfigStore.getActiveProfile(this) == ConfigStore.SETTINGS_CONFIG_ID) {
            ConfigStore.setActiveProfile(this, ConfigStore.createConfig(this))
        }
        val next = (ConfigStore.getFlashMode(this) + 1) % 3
        if (!ConfigStore.setActiveProfileValue(this, FLASH_MODE_KEY, next.toString())) return
        // making a profile just to hold the bolt only changes the id, its
        // bind time values are the same defaults, so dont rebind on the
        // next resume and reset the users zoom for nothing
        cameraConfigSignature = currentCameraConfigSignature()
        imageCapture?.setFlashMode(toCameraFlashMode(next))
        NativeBridge.setFlashMode(next)
    }

    /** Call once per capture, right when it's handed off for processing. */
    private fun beginProcessingJob() {
        val count = activeProcessingJobs.incrementAndGet()
        runOnUiThread {
            processingIndicator.text = processingIndicatorText(count)
            processingIndicator.visibility = View.VISIBLE
            processingProgress.progress = 0
            processingProgress.visibility = View.VISIBLE
        }
    }

    /** Call exactly once per beginProcessingJob, at whichever terminal outcome that capture reaches. */
    private fun endProcessingJob() {
        val count = activeProcessingJobs.decrementAndGet()
        runOnUiThread {
            if (count <= 0) {
                processingIndicator.visibility = View.GONE
                processingProgress.visibility = View.GONE
            } else {
                processingIndicator.text = processingIndicatorText(count)
            }
            // Reset regardless whether this was the last job or there's another queued up
            // right behind it, either way "back to start" is correct here in my opinion.
            processingProgress.progress = 0
        }
    }

    /**
     * A rough "is this actually moving?" signal, not a precise
     * percentage deliberately coarse checkpoints through the
     * pipeline's stages rather than tracking real byte/row counts,
     * since the point is reassurance that it's not hung, not accuracy i
     * imagine a none ISP sped up pipeline is annoying to most users and a
     * visual feedback is very usefull sign.
     */
    private fun reportProgress(percent: Int) {
        runOnUiThread { processingProgress.progress = percent }
    }

    /** "Processing image…" for one, "Processing images (N)…" once a spammed shutter has several in flight, pretty simple. */
    private fun processingIndicatorText(count: Int): String =
        if (count <= 1) {
            getString(R.string.processing_indicator_single)
        } else {
            getString(R.string.processing_indicator_multiple, count)
        }

    private fun startCamera() {
        if (cameraStartRequested) return
        cameraStartRequested = true
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            // freeze the bind values now. if settings move while the
            // provider is opening, the retry below picks them up
            val bindConfig = snapshotCameraConfig()
            try {
                val provider = providerFuture.get()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                // front is opt in, no front camera just stays on back
                val frontRequested = bindConfig.facing == 1
                val frontAvailable = frontRequested &&
                    runCatching { provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
                val selector = if (frontAvailable) CameraSelector.DEFAULT_FRONT_CAMERA
                    else CameraSelector.DEFAULT_BACK_CAMERA

                val captureBuilder = ImageCapture.Builder()
                    .setCaptureMode(resolveCaptureMode(provider, selector, bindConfig.captureMode))
                    .setJpegQuality(bindConfig.captureJpeg)
                    .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                // CameraX 1.3.4 has 4:3 and 16:9 here, 1:1 is done
                // as a centre crop later instead
                when (bindConfig.aspect) {
                    1 -> captureBuilder.setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    2 -> captureBuilder.setTargetAspectRatio(AspectRatio.RATIO_16_9)
                }
                val capture = captureBuilder.build()

                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, preview, capture)
                imageCapture = capture

                // check again after bind, bolt stays hidden until then
                val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
                flashAvailable = hasFlash
                NativeBridge.setFlashAvailable(hasFlash)
                applyFlashModeFromConfig()
                applyExposure(bindConfig.exposureEv)

                // Reflects the ACTUAL applied zoom (CameraX can clamp/
                // settle it slightly differently from what onPinchZoom
                // requested), and also fires once immediately with the
                // starting state, zoom_start only applies on that first
                // callback, later pinches stay in control
                val zoomStart = bindConfig.zoomStart
                var zoomStartApplied = false
                camera?.cameraInfo?.zoomState?.observe(this) { state ->
                    if (!zoomStartApplied) {
                        zoomStartApplied = true
                        val target = zoomStart.coerceIn(state.minZoomRatio, state.maxZoomRatio)
                        camera?.cameraControl?.setZoomRatio(target)
                    }
                    NativeBridge.setZoomRatio(state.zoomRatio)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                Toast.makeText(this, R.string.camera_start_failed, Toast.LENGTH_LONG).show()
                camera = null
                imageCapture = null
                flashAvailable = false
                cameraConfigSignature = null
                NativeBridge.setFlashAvailable(false)
            } finally {
                // failed bind gets retried on next resume. success
                // just leaves camera != null so onResume does nothing
                cameraStartRequested = false
                if (camera != null) {
                    // stamp what was really bound, not whatever settings
                    // happen to say now, then retry if they moved
                    cameraConfigSignature = bindConfig.signature
                    if (currentCameraConfigSignature() != bindConfig.signature) {
                        startCamera()
                    }
                } else {
                    cameraConfigSignature = null
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 0 latency (shipped), 1 quality, 2 zsl if the camera supports it */
    @OptIn(ExperimentalZeroShutterLag::class)
    private fun resolveCaptureMode(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        mode: Int
    ): Int =
        when (mode) {
            1 -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
            2 -> {
                val available = runCatching { provider.hasCamera(selector) }.getOrDefault(false)
                val zslSupported = available && provider.getAvailableCameraInfos().any { info ->
                    info.cameraSelector.lensFacing == selector.lensFacing && info.isZslSupported
                }
                if (zslSupported) ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
            }
            else -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
        }

    /** ev is rounded to the camera step and clamped to its range */
    private fun applyExposure(ev: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        val range = state.exposureCompensationRange
        val index = Math.round(ev / step)
            .coerceIn(range.lower, range.upper)
        cam.cameraControl.setExposureCompensationIndex(index)
    }

    /** [scaleFactor] is a multiplier from ScaleGestureDetector, eg: 1.02 or 0.97 per update. */
    private fun onPinchZoom(scaleFactor: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        val newRatio = (zoomState.zoomRatio * scaleFactor)
            .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        cam.cameraControl.setZoomRatio(newRatio)
    }

    /** [x]/[y] are raw view pixel coordinates within previewView's own bounds. */
    private fun onTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        // 1 af, 2 ae, 4 awb. 3 (af|ae) is what shipped;
        // empty or junk mask still gets af so a tap always does something
        var flags = 0
        val configured = ConfigStore.getFocusFlags(this)
        if (configured and 1 != 0) flags = flags or FocusMeteringAction.FLAG_AF
        if (configured and 2 != 0) flags = flags or FocusMeteringAction.FLAG_AE
        if (configured and 4 != 0) flags = flags or FocusMeteringAction.FLAG_AWB
        if (flags == 0) flags = FocusMeteringAction.FLAG_AF

        val action = FocusMeteringAction.Builder(point, flags)
            .setAutoCancelDuration(ConfigStore.getFocusCancelSeconds(this).toLong(), TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    private fun onShutterTapped() {
        val capture = imageCapture ?: return
        NativeBridge.setShutterEnabled(false)
        capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val buffer = image.planes[0].buffer
                val jpegBytes = ByteArray(buffer.remaining())
                buffer.get(jpegBytes)
                val rotationDegrees = image.imageInfo.rotationDegrees
                image.close()

                // Staged to durable app private storage before anything
                // else happens this is what actually protects the shot
                // if the app process gets killed a moment from now, in
                // place of a background execution permission Cam0
                // deliberately doesn't want. the look is staged with it
                // so later edits dont reach this shot
                val settings = CaptureSettings.snapshot(this@MainActivity)
                val pendingId = PendingCaptureStore.stage(
                    this@MainActivity,
                    jpegBytes,
                    rotationDegrees,
                    settings.serialize()
                )

                // The exposure is already frozen
                // at this point, movement from here on can't
                // touch this shot. Re enable the shutter now rather than
                // after the much slower decode/tone map/sharpen/save
                // pipeline below, so the user isn't stuck holding the
                // phone still (or wondering why a spammed shutter "isn't
                // working") through processing.
                //
                // Exception, no save folder known yet (first run, or a
                // lost folder grant) that path shows a blocking dialog
                // and stashes this bitmap in pendingCaptureBitmap, and
                // a second capture landing before that resolves would
                // clobber it, so the shutter stays locked through that
                // rare path.
                if (PhotoStore.savedTreeUri(this@MainActivity) != null) {
                    runOnUiThread { NativeBridge.setShutterEnabled(true) }
                }

                beginProcessingJob()
                photoProcessingExecutor.execute { processAndSaveCapture(pendingId) }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.e(TAG, "Capture failed", exception)
                runOnUiThread {
                    Toast.makeText(this@MainActivity, R.string.capture_failed, Toast.LENGTH_SHORT).show()
                    NativeBridge.setShutterEnabled(true)
                }
            }
        })
    }

    /** Deterministic, unrecoverable decode failure vs. an OutOfMemoryError obviously need different handling, this tells them apart. */
    private class CaptureDecodeException : Exception()

    /** the look frozen at shutter time so a later settings edit cant change a shot */
    private data class CaptureSettings(
        val pipelineEnabled: Boolean,
        val squareCrop: Boolean,
        val adjustments: LinearAdjustments,
        val params: FloatArray
    ) {
        companion object {
            private const val FIELD_COUNT = 22

            fun snapshot(context: Context): CaptureSettings = CaptureSettings(
                pipelineEnabled = ConfigStore.isPipelineEnabled(context),
                squareCrop = ConfigStore.getAspect(context) == 3,
                adjustments = LinearAdjustments.from(context),
                params = floatArrayOf(
                    ConfigStore.getSCurveStrength(context),
                    ConfigStore.getSharpenAmount(context),
                    ConfigStore.getSharpenRadius(context).toFloat(),
                    ConfigStore.getShadows(context),
                    ConfigStore.getHighlights(context),
                    ConfigStore.getVignette(context),
                    ConfigStore.getClarity(context),
                    ConfigStore.getLocalToneMap(context),
                    ConfigStore.getDenoiseSoft(context)
                )
            )

            fun parse(text: String?): CaptureSettings? {
                val lines = text?.lines() ?: return null
                if (lines.size != FIELD_COUNT) return null
                val values = FloatArray(FIELD_COUNT)
                for (i in lines.indices) {
                    val value = lines[i].trim().toFloatOrNull() ?: return null
                    if (!value.isFinite()) return null
                    values[i] = value
                }
                return CaptureSettings(
                    pipelineEnabled = values[0] != 0f,
                    squareCrop = values[1] != 0f,
                    adjustments = LinearAdjustments(
                        brightness = values[2],
                        brightnessBias = values[3],
                        saturation = values[4],
                        whiteBalanceRed = values[5],
                        whiteBalanceGreen = values[6],
                        whiteBalanceBlue = values[7],
                        contrast = values[8],
                        hueDegrees = values[9],
                        tintRed = values[10],
                        tintGreen = values[11],
                        tintBlue = values[12]
                    ),
                    params = values.copyOfRange(13, FIELD_COUNT)
                )
            }
        }

        fun serialize(): String {
            val values = mutableListOf<Float>()
            values.add(if (pipelineEnabled) 1f else 0f)
            values.add(if (squareCrop) 1f else 0f)
            values.add(adjustments.brightness)
            values.add(adjustments.brightnessBias)
            values.add(adjustments.saturation)
            values.add(adjustments.whiteBalanceRed)
            values.add(adjustments.whiteBalanceGreen)
            values.add(adjustments.whiteBalanceBlue)
            values.add(adjustments.contrast)
            values.add(adjustments.hueDegrees)
            values.add(adjustments.tintRed)
            values.add(adjustments.tintGreen)
            values.add(adjustments.tintBlue)
            params.forEach { values.add(it) }
            return values.joinToString("\n") { it.toString() }
        }
    }

    /**
     * Everything slow JPEG decode, rotation, brightness/saturation,
     * tone curve, sharpening, then handing off to be saved. Runs on
     * photoProcessingExecutor, well after the shutter's already been
     * re enabled for the next shot. [pendingId] identifies the staged
     * raw bytes in [PendingCaptureStore] both for a fresh capture and
     * for one recovered from a previous run, this is the same pipeline.
     *
     * A big photo's full processing pipeline can need several full
     * resolution buffers at once , which can ofcourse
     * genuinely run out of memory on a constrained device. Since the
     * raw capture is durably staged , simply letting an OutOfMemoryError
     * crash this would mean it just gets retried and crashes
     * again next launch, forever. Instead this
     * degrades in stages, full pipeline, then the same but skipping
     * the tone curve/sharpening, then
     * as a last resort writes the original camera encoded bytes
     * straight through with no decode at all, which cannot itself run
     * out of memory in any meaningful way.
     */
    private fun processAndSaveCapture(pendingId: String) {
        val jpegBytes = PendingCaptureStore.readBytes(this, pendingId)
        if (jpegBytes == null) {
            // Nothing staged under this id anymore nothing to do.
            endProcessingJob()
            return
        }
        val rotationDegrees = PendingCaptureStore.readRotationDegrees(this, pendingId)
        // staged at shutter time, old staged shots with no file use live
        // values so they still finish instead of being stranded
        val settings = CaptureSettings.parse(PendingCaptureStore.readSettings(this, pendingId))
            ?: CaptureSettings.snapshot(this)
        reportProgress(5)

        val finalBitmap = try {
            buildProcessedBitmap(
                jpegBytes,
                rotationDegrees,
                settings
            )
        } catch (oom: OutOfMemoryError) {
            Log.w(TAG, "Out of memory applying tone curve/sharpening, retrying without them", oom)
            // No explicit System.gc() here on purpose forcing a full
            // GC pause on every retry, potentially many times across a
            // burst of shots, is exactly the kind of stop the world
            // stall that reads as the app freezing. Let the VM reclaim
            // in its own time the retry below needs less memory.
            try {
                buildProcessedBitmap(
                    jpegBytes,
                    rotationDegrees,
                    settings.copy(pipelineEnabled = false)
                )
            } catch (oom2: OutOfMemoryError) {
                Log.w(TAG, "Still out of memory, saving the original capture unprocessed", oom2)
                null
            }
        } catch (decodeFailure: CaptureDecodeException) {
            // Same bytes will never decode differently on a future
            // retry, so unlike an OOM this genuinely is unrecoverable.
            Log.e(TAG, "Failed to decode captured image", decodeFailure)
            PendingCaptureStore.remove(this, pendingId)
            runOnUiThread { Toast.makeText(this, R.string.capture_failed, Toast.LENGTH_SHORT).show() }
            endProcessingJob()
            return
        }

        if (finalBitmap == null) {
            saveRawJpegBytes(jpegBytes, pendingId)
            return
        }

        // Folder check and save both happen right here.
        if (PhotoStore.savedTreeUri(this) == null) {
            runOnUiThread {
                pendingCaptureBitmap = finalBitmap
                pendingCaptureId = pendingId
                promptForSaveFolder()
            }
            return
        }
        saveBitmap(finalBitmap, pendingId)
    }

    /**
     * Decodes fresh from [jpegBytes] every call so a failed attempt never
     * leaves a half consumed/recycled bitmap for the next attempt to
     * trip over decoding a JPEG is comparatively cheap next to the
     * buffer heavy steps that follow, so repeating it is a small price
     * for not having to reason about cross attempt bitmap lifetimes.
     */
    private fun buildProcessedBitmap(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        settings: CaptureSettings
    ): Bitmap {
        var decoded: Bitmap? = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            ?: throw CaptureDecodeException()
        reportProgress(20)
        var rotated: Bitmap? = null
        var colourAdjusted: Bitmap? = null
        val adjustments = settings.adjustments
        val params = settings.params
        try {
            rotated = if (rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                val result = Bitmap.createBitmap(decoded!!, 0, 0, decoded!!.width, decoded!!.height, matrix, true)
                if (result !== decoded) {
                    decoded!!.recycle()
                    decoded = null
                }
                result
            } else {
                val d = decoded!!
                decoded = null
                d
            }
            if (settings.squareCrop) {
                val cropped = centerSquare(rotated!!)
                if (cropped !== rotated) {
                    rotated!!.recycle()
                    rotated = cropped
                }
            }
            reportProgress(35)

            // fused native path folds colour matrix, tone curve and
            // sharpening into in place passes on the rotated bitmap so
            // no extra full size colour bitmap gets allocated
            val fused = settings.pipelineEnabled && NativeBridge.enhanceBitmapFull(
                rotated!!,
                ColourAdjustments.captureMatrix(adjustments),
                params
            )
            if (fused) {
                val result = rotated!!
                rotated = null
                reportProgress(55)
                reportProgress(85)
                return result
            }

            // Brightness/saturation/white balance baked in first, then the
            // real tone curve and sharpening pipeline on top same order the live preview approximates.
            colourAdjusted = ColourAdjustments.applyToBitmap(rotated!!, adjustments)
            rotated!!.recycle()
            rotated = null
            reportProgress(55)

            if (!settings.pipelineEnabled) {
                val result = colourAdjusted!!
                colourAdjusted = null
                reportProgress(85)
                return result
            }

            val enhanced = PhotoEnhancer.enhance(colourAdjusted!!, params)
            // PhotoEnhancer may have edited colourAdjusted in place
            if (enhanced !== colourAdjusted) colourAdjusted!!.recycle()
            colourAdjusted = null
            reportProgress(85)
            return enhanced
        } finally {
            // Whichever intermediate bitmap didn't reach its own
            // recycle() call above (most likely because PhotoEnhancer
            // threw an OutOfMemoryError partway through :<) gets cleaned
            // up here immediately, rather than waiting on GC while
            // memory's already tight.
            decoded?.takeIf { !it.isRecycled }?.recycle()
            rotated?.takeIf { !it.isRecycled }?.recycle()
            colourAdjusted?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    /** centre crop for aspect 3, CameraX 1.3.4 has no 1:1 capture */
    private fun centerSquare(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height)
        if (size == source.width && size == source.height) return source
        return Bitmap.createBitmap(
            source,
            (source.width - size) / 2,
            (source.height - size) / 2,
            size,
            size
        )
    }

    /**
     * The LAST RESORT path writes the original camera JPEG straight
     * through with no Bitmap decode at all, so it can't itself run out
     * of memory. Used when even a plain decode + colour adjustment
     * couldn't fit in available memory the shot is preserved, just
     * without any of the look adjustments.
     *
     * Runs synchronously on the caller's thread deliberately (see
     * [saveBitmap]'s doc for why resubmitting this to
     * photoProcessingExecutor as a separate task was a real bug).
     * Callers must already be on a background thread.
     */
    private fun saveRawJpegBytes(jpegBytes: ByteArray, pendingId: String) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        reportProgress(60)
        val uri: Uri? = PhotoStore.createJpegFile(this, "IMG_$timestamp.jpg")
        var success = false
        var out: OutputStream? = null
        try {
            if (uri != null) {
                out = contentResolver.openOutputStream(uri)
                if (out != null) {
                    out.write(jpegBytes)
                    success = true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Save failed", e)
        } finally {
            out?.close()
        }
        reportProgress(100)
        if (success) {
            PendingCaptureStore.remove(this, pendingId)
        }
        runOnUiThread {
            Toast.makeText(
                this,
                if (success) R.string.photo_saved_unprocessed else R.string.save_failed,
                Toast.LENGTH_SHORT
            ).show()
            NativeBridge.setShutterEnabled(true)
        }
        endProcessingJob()
    }

    /**
     * Compresses and writes [bitmap] to the chosen folder. Runs
     * synchronously on the caller's thread deliberately.
     *
     * This used to wrap its own body in another photoProcessingExecutor.execute{}
     * call, on the theory that it might be invoked from the UI thread
     * (the folder picker result) and needed to hop to the background.
     * That was a real bug tho when called from [processAndSaveCapture] (already
     * running on photoProcessingExecutor's single thread, mid burst of
     * several captures), that self submission queued this save BEHIND
     * every other already queued capture's processing step, since the
     * executor is single threaded and strictly FIFO so with several
     * photos in flight, EVERY save would wait for EVERY photo's
     * processing to finish first, not just its own. The progress bar
     * would tick through each photo's early stages, over and over,
     * without any of them ever reaching "saved". Now this runs inline
     * as part of the same task that just finished processing the same
     * photo  [saveBitmapFromUiThread] below covers the one call site
     * that's on the UI thread and needs to hop first.
     */
    private fun saveBitmap(bitmap: Bitmap, pendingId: String) {
        // Includes milliseconds a spammed shutter can easily produce
        // two saves within the same second, and without that the
        // second file would silently overwrite the first.
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        reportProgress(90)
        val uri: Uri? = PhotoStore.createJpegFile(this, "IMG_$timestamp.jpg")
        var success = false
        var out: OutputStream? = null
        try {
            if (uri != null) {
                out = contentResolver.openOutputStream(uri)
                if (out != null) {
                    // jpeg 92 by default is way faster than
                    // PNG's lossless compression for photographic
                    // content, and 92 is high enough that the loss vs.
                    // 100 is not visually meaningful while still encoding
                    // noticeably faster than 100.
                    success = bitmap.compress(Bitmap.CompressFormat.JPEG, ConfigStore.getSaveJpeg(this), out)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Save failed", e)
        } finally {
            out?.close()
            bitmap.recycle()
        }
        reportProgress(100)
        // Only remove the staged raw copy once it's actually landed
        // in the real destination a save failure might be transient
        // (disk full, permission hiccup), so leave it staged to
        // retry on the next launch rather than losing the shot.
        if (success) {
            PendingCaptureStore.remove(this, pendingId)
        }
        runOnUiThread {
            Toast.makeText(
                this,
                if (success) R.string.photo_saved else R.string.save_failed,
                Toast.LENGTH_SHORT
            ).show()
            NativeBridge.setShutterEnabled(true)
        }
        endProcessingJob()
    }

    /** For the one call site genuinely on the UI thread (the folder picker's result) hops to the background before saving. */
    private fun saveBitmapFromUiThread(bitmap: Bitmap, pendingId: String) {
        photoProcessingExecutor.execute { saveBitmap(bitmap, pendingId) }
    }

    private fun openGallery() {
        startActivity(Intent(this, GalleryActivity::class.java))
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        photoProcessingExecutor.shutdown()
    }

    companion object {
        private const val TAG = "Cam0"
        private const val FLASH_MODE_KEY = "flash_mode"
    }
}