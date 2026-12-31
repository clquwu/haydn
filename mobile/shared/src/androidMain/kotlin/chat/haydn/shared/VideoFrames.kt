package chat.haydn.shared

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Takes each picture from [input], where the decoder puts it, and draws it in the size of [output], where the encoder reads it.
 * Everything here belongs to one thread at a time: the one that calls it.
 */
internal class VideoFrames(private val output: Surface, private val width: Int, private val height: Int) : AutoCloseable {
    /** Videos for bright screens have to be turned into ordinary ones, or they look grey. */
    enum class Brightness { ORDINARY, HLG, PQ }

    var brightness = Brightness.ORDINARY

    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var thread: HandlerThread? = null
    private val ready = Semaphore(0)
    private var texture: SurfaceTexture? = null
    private var program = 0
    private val matrix = FloatArray(16)
    private val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }
    lateinit var input: Surface
        private set

    init {
        try {
            begin()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun begin() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0)
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        current()
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0])
        for ((what, value) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE,
        )) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, what, value)
        val thread = HandlerThread("haydn-video").also { it.start(); this.thread = it }
        texture = SurfaceTexture(names[0]).also {
            it.setOnFrameAvailableListener({ ready.release() }, Handler(thread.looper))
            input = Surface(it)
        }
    }

    /** The encoder of this coroutine can have been worked on by another thread before. */
    private fun current() = check(EGL14.eglMakeCurrent(display, window, window, context)) { "No picture to draw on" }

    /** The next picture from the decoder. */
    fun pass(atUs: Long) {
        if (!ready.tryAcquire(5, TimeUnit.SECONDS)) throw IOException("A picture never came")
        current()
        val texture = requireNotNull(texture)
        texture.updateTexImage()
        texture.getTransformMatrix(matrix)
        if (program == 0) program = build()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "place"), 1, false, matrix, 0)
        // A quarter of a new pixel in each direction. Four of them together keep thin lines from flickering.
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "quarter"), 0.25f / width, 0.25f / height)
        val corner = GLES20.glGetAttribLocation(program, "corner")
        GLES20.glEnableVertexAttribArray(corner)
        GLES20.glVertexAttribPointer(corner, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glGetError().let { if (it != GLES20.GL_NO_ERROR) throw IOException("Drawing failed: $it") }
        EGLExt.eglPresentationTimeANDROID(display, window, atUs * 1000)
        if (!EGL14.eglSwapBuffers(display, window)) throw IOException("The encoder didn't take a picture")
    }

    private fun build(): Int {
        val bright = when (brightness) { Brightness.ORDINARY -> ""; Brightness.HLG -> HLG; Brightness.PQ -> PQ }
        val name = GLES20.glCreateProgram()
        for ((kind, text) in listOf(GLES20.GL_VERTEX_SHADER to CORNERS, GLES20.GL_FRAGMENT_SHADER to pixels(bright))) {
            val shader = GLES20.glCreateShader(kind)
            GLES20.glShaderSource(shader, text)
            GLES20.glCompileShader(shader)
            GLES20.glAttachShader(name, shader)
            GLES20.glDeleteShader(shader)
        }
        GLES20.glLinkProgram(name)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(name, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] != GLES20.GL_TRUE) throw IOException("Drawing isn't possible: ${GLES20.glGetProgramInfoLog(name)}")
        return name
    }

    override fun close() {
        if (display !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            if (context !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        }
        display = EGL14.EGL_NO_DISPLAY
        if (::input.isInitialized) input.release()
        texture?.release()
        thread?.quitSafely()
        output.release()
    }

    private companion object {
        const val CORNERS = """
            attribute vec2 corner;
            varying vec2 at;
            void main() {
                gl_Position = vec4(corner, 0.0, 1.0);
                at = corner * 0.5 + 0.5;
            }
        """

        fun pixels(bright: String) = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES picture;
            uniform mat4 place;
            uniform vec2 quarter;
            varying vec2 at;
            $bright
            vec3 pixel(vec2 p) { return texture2D(picture, (place * vec4(p, 0.0, 1.0)).xy).rgb; }
            void main() {
                vec3 c = (pixel(at + quarter) + pixel(at - quarter) + pixel(at + vec2(quarter.x, -quarter.y)) + pixel(at + vec2(-quarter.x, quarter.y))) * 0.25;
                ${if (bright.isEmpty()) "" else "c = ordinary(light(c));"}
                gl_FragColor = vec4(c, 1.0);
            }
        """.trimIndent()

        /** 1.0 is the white of an ordinary video. Brighter places keep their color and come close to white. */
        private const val ORDINARY = """
            vec3 ordinary(vec3 c) {
                float most = max(max(c.r, c.g), max(c.b, 0.0001));
                float shown = most <= 0.75 ? most : 0.75 + 0.25 * (1.0 - exp(-(most - 0.75) / 0.75));
                c *= shown / most;
                c = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187) * c;
                return pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2));
            }
        """

        const val HLG = ORDINARY + """
            float scene(float e) { return e <= 0.5 ? e * e / 3.0 : (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0; }
            vec3 light(vec3 e) {
                vec3 s = vec3(scene(e.r), scene(e.g), scene(e.b));
                float y = max(dot(s, vec3(0.2627, 0.6780, 0.0593)), 0.0001);
                return s * pow(y, 0.2) * (1000.0 / 203.0);
            }
        """

        const val PQ = ORDINARY + """
            vec3 light(vec3 e) {
                vec3 p = pow(clamp(e, 0.0, 1.0), vec3(1.0 / 78.84375));
                return pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * (10000.0 / 203.0);
            }
        """
    }
}
