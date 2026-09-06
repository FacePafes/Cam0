// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.Manifest
import android.app.AlertDialog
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
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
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

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: CameraOverlayView
    private lateinit var processingIndicator: TextView
    private lateinit var processingProgress: ProgressBar
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var photoProcessingExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null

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
                pendingCaptureBitmap?.recycle()
                pendingCaptureBitmap = null
                // Deliberately NOT removed from PendingCaptureStore, the
                // raw capture stays staged so it can be retried once a
                // folder is eventually chosen, only the decoded/enhanced
                // in memory bitmap above is thrown away.
                pendingCaptureId = null
                NativeBridge.setShutterEnabled(true)
                endProcessingJob()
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
        applyPreviewColourAdjustments()

        NativeBridge.shutterListener = { onShutterTapped() }
        NativeBridge.galleryListener = { openGallery() }
        NativeBridge.settingsListener = { openSettings() }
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
        applyPreviewColourAdjustments()
    }

    private fun applyPreviewColourAdjustments() {
        ColourAdjustments.applyToView(
            previewView,
            LinearAdjustments.from(this),
            ConfigStore.getSCurveStrength(this)
        )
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
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                imageCapture = capture

                // Reflects the ACTUAL applied zoom (CameraX can clamp/
                // settle it slightly differently from what onPinchZoom
                // requested), and also fires once immediately with the
                // starting 1.0x state this is the only place the zoom
                // readout gets updated from.
                camera?.cameraInfo?.zoomState?.observe(this) { state ->
                    NativeBridge.setZoomRatio(state.zoomRatio)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                Toast.makeText(this, R.string.camera_start_failed, Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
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
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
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
                // deliberately doesn't want.
                val pendingId = PendingCaptureStore.stage(this@MainActivity, jpegBytes, rotationDegrees)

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
        reportProgress(5)

        val finalBitmap = try {
            buildProcessedBitmap(jpegBytes, rotationDegrees, applyEnhancement = true)
        } catch (oom: OutOfMemoryError) {
            Log.w(TAG, "Out of memory applying tone curve/sharpening, retrying without them", oom)
            // No explicit System.gc() here on purpose forcing a full
            // GC pause on every retry, potentially many times across a
            // burst of shots, is exactly the kind of stop the world
            // stall that reads as the app freezing. Let the VM reclaim
            // in its own time the retry below needs less memory.
            try {
                buildProcessedBitmap(jpegBytes, rotationDegrees, applyEnhancement = false)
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
    private fun buildProcessedBitmap(jpegBytes: ByteArray, rotationDegrees: Int, applyEnhancement: Boolean): Bitmap {
        var decoded: Bitmap? = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            ?: throw CaptureDecodeException()
        reportProgress(20)
        var rotated: Bitmap? = null
        var colourAdjusted: Bitmap? = null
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
            reportProgress(35)

            // Brightness/saturation/white balance baked in first, then the
            // real tone curve and sharpening pipeline on top same order the live preview approximates.
            colourAdjusted = ColourAdjustments.applyToBitmap(rotated!!, LinearAdjustments.from(this))
            rotated!!.recycle()
            rotated = null
            reportProgress(55)

            if (!applyEnhancement) {
                val result = colourAdjusted!!
                colourAdjusted = null
                return result
            }

            val enhanced = PhotoEnhancer.enhance(
                colourAdjusted!!,
                ConfigStore.getSCurveStrength(this),
                ConfigStore.getSharpenAmount(this),
                ConfigStore.getSharpenRadius(this)
            )
            colourAdjusted!!.recycle()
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
                    // JPEG at 92, encoding is dramatically faster than
                    // PNG's lossless compression for photographic
                    // content, and 92 is high enough that the loss vs.
                    // 100 is not visually meaningful while still encoding
                    // noticeably faster than 100.
                    success = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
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
    }
}