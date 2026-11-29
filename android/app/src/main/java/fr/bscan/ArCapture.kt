package fr.bscan

import android.app.Activity
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Capture avec ARCore : chaque photo est enregistrée avec la position de la caméra (en mètres).
 * Le serveur s'en sert pour donner la taille réelle et la verticale au modèle.
 *
 * Limite : la photo est l'image « processeur » d'ARCore. On choisit la plus grande résolution
 * proposée par le téléphone, souvent 1920x1080 ; c'est suffisant, le serveur réduit à 1600 px.
 */
class ArCapturer(private val activity: Activity, private val folder: File) : Capturer {
    override val hasPoses = true

    var session: Session? = null
        private set
    @Volatile var tracking = false
        private set
    var onTrackingChanged: ((Boolean) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicReference<((Shot) -> Unit)?>(null)
    private var counter = 0

    /** Crée la session. Renvoie null si tout va bien, sinon un message pour l'utilisateur. */
    fun open(): String? {
        return try {
            val api = ArCoreApk.getInstance()
            val availability = api.checkAvailability(activity)
            if (availability.isTransient) return "ARCore se prépare, réessaie dans un instant"
            if (!availability.isSupported) return "Ce téléphone ne gère pas ARCore"
            if (api.requestInstall(activity, true) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                return "Installation d'ARCore demandée, reviens ensuite dans l'appli"
            }
            val s = Session(activity)
            // Plus grande image processeur disponible = meilleure photo
            s.getSupportedCameraConfigs(CameraConfigFilter(s))
                .maxByOrNull { it.imageSize.width.toLong() * it.imageSize.height }
                ?.let { s.cameraConfig = it }
            val config = Config(s)
            config.setFocusMode(Config.FocusMode.AUTO)
            config.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE)
            s.configure(config)
            session = s
            null
        } catch (e: Exception) {
            "ARCore indisponible : ${e.javaClass.simpleName}"
        }
    }

    override fun capture(onShot: (Shot) -> Unit) {
        // Une seule prise à la fois : si la précédente n'est pas finie, on ignore
        pending.compareAndSet(null, onShot)
    }

    /** Appelée sur le fil OpenGL à chaque image. */
    fun onFrame(frame: Frame) {
        val isTracking = frame.camera.trackingState == TrackingState.TRACKING
        if (isTracking != tracking) {
            tracking = isTracking
            main.post { onTrackingChanged?.invoke(isTracking) }
        }
        val callback = pending.getAndSet(null) ?: return
        if (!isTracking) {
            main.post { callback(Shot(null, false, null, error = "Suivi perdu : bouge lentement")) }
            return
        }
        val pose = frame.camera.pose
        val t = pose.translation
        val z = pose.zAxis                       // la caméra regarde vers -Z
        val sample = PoseSample(t[0], t[1], t[2], -z[0], -z[1], -z[2])
        val jpeg = try {
            frame.acquireCameraImage().use { toJpeg(it) }
        } catch (e: Exception) {
            main.post { callback(Shot(null, false, null, error = "Image caméra indisponible")) }
            return
        }
        // Écriture et contrôle de netteté hors du fil OpenGL
        val file = File(folder, "img_%04d.jpg".format(counter++))
        worker.execute {
            file.writeBytes(jpeg)
            val sharp = ImageQuality.isSharp(file)
            main.post { callback(Shot(file, sharp, sample)) }
        }
    }

    override fun close() {
        session?.close()
        session = null
        worker.shutdown()
    }

    private fun toJpeg(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val nv21 = ByteArray(w * h * 3 / 2)
        var pos = 0
        val yBuf = yPlane.buffer
        for (row in 0 until h) {
            yBuf.position(row * yPlane.rowStride)
            yBuf.get(nv21, pos, w)
            pos += w
        }
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                nv21[pos++] = vBuf.get(row * vPlane.rowStride + col * vPlane.pixelStride)
                nv21[pos++] = uBuf.get(row * uPlane.rowStride + col * uPlane.pixelStride)
            }
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 92, out)
        return out.toByteArray()
    }
}

/** Dessine le flux de la caméra ARCore et alimente le capturer image par image. */
private class ArRenderer(private val activity: Activity, private val capturer: ArCapturer) :
    GLSurfaceView.Renderer {
    private var textureId = 0
    private var program = 0
    private var posLoc = 0
    private var texLoc = 0
    private var viewW = 0
    private var viewH = 0
    private var geometryChanged = true

    private val quadCoords: FloatBuffer = floatBuffer(floatArrayOf(-1f, -1f, -1f, 1f, 1f, -1f, 1f, 1f))
    private val quadTexCoords: FloatBuffer = floatBuffer(FloatArray(8))

    private fun floatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(data); position(0) }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val vs = compile(GLES20.GL_VERTEX_SHADER, """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() { gl_Position = a_Position; v_TexCoord = a_TexCoord; }
        """.trimIndent())
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() { gl_FragColor = texture2D(sTexture, v_TexCoord); }
        """.trimIndent())
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        posLoc = GLES20.glGetAttribLocation(program, "a_Position")
        texLoc = GLES20.glGetAttribLocation(program, "a_TexCoord")
        capturer.session?.setCameraTextureName(textureId)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewW = width
        viewH = height
        geometryChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val session = capturer.session ?: return
        if (geometryChanged && viewW > 0) {
            session.setDisplayGeometry(displayRotation(), viewW, viewH)
            geometryChanged = false
        }
        try {
            val frame = session.update()
            if (frame.hasDisplayGeometryChanged()) {
                quadCoords.position(0)
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadCoords,
                    Coordinates2d.TEXTURE_NORMALIZED, quadTexCoords)
            }
            if (frame.timestamp != 0L) drawBackground()
            capturer.onFrame(frame)
        } catch (e: Exception) {
            // Session en pause ou caméra indisponible : on réessaie à l'image suivante
        }
    }

    private fun drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUseProgram(program)
        quadCoords.position(0)
        quadTexCoords.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        GLES20.glDepthMask(true)
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        (activity.getSystemService(android.content.Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.rotation.takeIf { it in listOf(Surface.ROTATION_0, Surface.ROTATION_90,
                Surface.ROTATION_180, Surface.ROTATION_270) } ?: Surface.ROTATION_0

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }
}

/** Vue caméra ARCore, liée au cycle de vie de l'écran (reprise et pause de la session). */
@Composable
fun ArCameraView(activity: Activity, capturer: ArCapturer) {
    val owner = LocalLifecycleOwner.current
    val glRef = remember { arrayOfNulls<GLSurfaceView>(1) }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    try { capturer.session?.resume() } catch (e: Exception) { /* caméra occupée */ }
                    glRef[0]?.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    glRef[0]?.onPause()
                    capturer.session?.pause()
                }
                else -> {}
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            glRef[0]?.onPause()
            capturer.session?.pause()
        }
    }

    AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
        GLSurfaceView(ctx).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(ArRenderer(activity, capturer))
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            glRef[0] = this
            // L'écran est déjà au premier plan quand la vue est créée
            try { capturer.session?.resume() } catch (e: Exception) { /* caméra occupée */ }
            onResume()
        }
    })
}
