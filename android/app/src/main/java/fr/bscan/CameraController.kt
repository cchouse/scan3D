package fr.bscan

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors

/** Repli sans ARCore : photos pleine résolution avec CameraX, mais sans positions ni taille réelle. */
class CameraController(private val context: Context) : Capturer {
    override val hasPoses = false

    private val imageCapture: ImageCapture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .build()
    private val folder = File(context.cacheDir, "scan_${System.currentTimeMillis()}").apply { mkdirs() }
    private var counter = 0
    private val worker = Executors.newSingleThreadExecutor()

    fun bind(owner: LifecycleOwner, view: PreviewView) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            provider.unbindAll()
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
        }, ContextCompat.getMainExecutor(context))
    }

    override fun capture(onShot: (Shot) -> Unit) {
        val file = File(folder, "img_%04d.jpg".format(counter++))
        val opts = ImageCapture.OutputFileOptions.Builder(file).build()
        imageCapture.takePicture(opts, worker, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                val sharp = ImageQuality.isSharp(file)
                ContextCompat.getMainExecutor(context).execute { onShot(Shot(file, sharp, null)) }
            }

            override fun onError(e: ImageCaptureException) {
                file.delete()
                ContextCompat.getMainExecutor(context).execute {
                    onShot(Shot(null, false, null, error = "Échec de la prise de vue"))
                }
            }
        })
    }

    override fun close() {
        worker.shutdown()
    }
}

@Composable
fun CameraPreview(controller: CameraController) {
    val owner = LocalLifecycleOwner.current
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx -> PreviewView(ctx).also { controller.bind(owner, it) } })
}
