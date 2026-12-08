package com.vrhub.app.spatial

import android.app.Activity
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import android.widget.Toast
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.tan

/**
 * Side-by-side Cardboard renderer with ARCore passthrough.
 *
 * Each eye draws the ARCore camera feed (an external OES texture) through a distortion mesh
 * that applies the Cardboard v1 lens correction, so the view looks correct once seen through
 * the physical lenses. Head pose comes from [CardboardHeadTracker] via [setHeadPose]; position
 * is not yet tracked (that needs ARCore pose integration, a later step).
 *
 * CameraX must be fully unbound before this view's onResume() runs ARCore's session.resume():
 * Android's camera is exclusive to one client at a time.
 */
class CardboardStereoView(private val activity: Activity) : GLSurfaceView(activity) {
    private val arCore = ArCoreSessionController(activity)
    private val rendererImpl: StereoRenderer

    init {
        rendererImpl = StereoRenderer(arCore) { message -> onArCoreError(message) }
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(rendererImpl)
        renderMode = RENDERMODE_CONTINUOUSLY
        setBackgroundColor(android.graphics.Color.BLACK)
    }

    fun setHeadPose(yaw: Float, pitch: Float, roll: Float) {
        rendererImpl.setHeadPose(yaw, pitch, roll)
    }

    fun recenter() = rendererImpl.recenter()

    /** On-screen debug: ARCore's last-known state, for diagnosing a black screen without logcat. */
    fun debugStatus(): String = arCore.lastStatus

    private fun onArCoreError(message: String) {
        Log.e(TAG, "ARCore error: $message")
        activity.runOnUiThread {
            Toast.makeText(activity, "AR passthrough unavailable: $message", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Starts (or resumes) the ARCore session. Deliberately does NOT start ARCore here: that must
     * happen from the GL thread's onSurfaceCreated(), after the OES texture exists and is set via
     * arCore.setCameraTexture() — starting it here on the UI thread races that setup and ARCore
     * ends up with no camera texture bound, producing a silently black feed.
     */
    override fun onResume() {
        super.onResume()
        if (arCore.isRunning) {
            arCore.resume { message -> onArCoreError(message) }
        }
        // else: first run — StereoRenderer.onSurfaceCreated() starts ARCore once the texture exists.
    }

    override fun onPause() {
        arCore.pause()
        super.onPause()
    }

    fun close() {
        arCore.close()
    }

    private class StereoRenderer(
        private val arCore: ArCoreSessionController,
        private val onError: (String) -> Unit
    ) : Renderer {
        @Volatile private var yaw = 0f
        @Volatile private var pitch = 0f
        @Volatile private var roll = 0f
        @Volatile private var yawZero = 0f

        private var program = 0
        private var positionHandle = 0
        private var uvHandle = 0
        private var oesTextureId = 0
        private var surfaceWidth = 1
        private var surfaceHeight = 1

        // Each eye gets its own distortion mesh (vertex grid): the eyes' UV crops differ.
        private var leftMesh: DistortionMesh? = null
        private var rightMesh: DistortionMesh? = null

        private val distortion = PolynomialRadialDistortion(CardboardViewerParams.DISTORTION_COEFFICIENTS)

        fun setHeadPose(y: Float, p: Float, r: Float) { yaw = y; pitch = p; roll = r }
        fun recenter() { yawZero = yaw }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            oesTextureId = createOesTexture()
            arCore.setCameraTexture(oesTextureId)
            // Safe to start only now: the texture exists and is already bound to the session
            // that start() is about to create, so ARCore has somewhere to write camera frames.
            if (!arCore.isRunning) {
                arCore.start(
                    onReady = { Log.i(TAG, "ARCore session started") },
                    onError = onError
                )
            }

            val vertexShader = """
                attribute vec2 aPosition;
                attribute vec2 aUv;
                varying vec2 vUv;
                void main() {
                    gl_Position = vec4(aPosition, 0.0, 1.0);
                    vUv = aUv;
                }
            """.trimIndent()
            val fragmentShader = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTexture;
                varying vec2 vUv;
                void main() {
                    gl_FragColor = texture2D(uTexture, vUv);
                }
            """.trimIndent()
            program = createProgram(vertexShader, fragmentShader)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            uvHandle = GLES20.glGetAttribLocation(program, "aUv")
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            surfaceWidth = width
            surfaceHeight = height
            leftMesh = buildDistortionMesh(isRightEye = false)
            rightMesh = buildDistortionMesh(isRightEye = true)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            val frame = arCore.updateFrame() ?: return // no session yet (permission/install pending)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

            val half = surfaceWidth / 2
            GLES20.glViewport(0, 0, half, surfaceHeight)
            leftMesh?.let { drawMesh(it, frame) }

            GLES20.glViewport(half, 0, surfaceWidth - half, surfaceHeight)
            rightMesh?.let { drawMesh(it, frame) }
        }

        private fun drawMesh(mesh: DistortionMesh, frame: Frame) {
            // Remap the mesh's view-space UVs through ARCore's current display transform, so the
            // camera texture is correctly rotated/cropped for the device's display orientation.
            mesh.updateTransformedUvs(frame)

            mesh.positionBuffer.position(0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, mesh.positionBuffer)

            mesh.uvBuffer.position(0)
            GLES20.glEnableVertexAttribArray(uvHandle)
            GLES20.glVertexAttribPointer(uvHandle, 2, GLES20.GL_FLOAT, false, 0, mesh.uvBuffer)

            GLES20.glDrawElements(GLES20.GL_TRIANGLES, mesh.indexCount, GLES20.GL_UNSIGNED_SHORT, mesh.indexBuffer)

            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(uvHandle)
        }

        /**
         * Builds a vertex grid covering one eye's NDC viewport ([-1,1] in both axes, since each
         * eye's glViewport already restricts drawing to its half of the screen). Each vertex's
         * position is pre-distorted by the Cardboard v1 *inverse* distortion, so that when GL
         * interpolates between warped vertices and the physical lens re-distorts the image, the
         * net result looks undistorted to the eye.
         *
         * UVs start as plain [0,1] grid UVs and are remapped per-frame through ARCore's display
         * transform in [DistortionMesh.updateTransformedUvs], since the camera texture's
         * orientation/crop depends on the current display rotation.
         */
        private fun buildDistortionMesh(isRightEye: Boolean): DistortionMesh {
            val fov = CardboardViewerParams.LEFT_EYE_FOV_ANGLES
            val maxTanAngle = maxOf(
                tan(Math.toRadians(fov[0].toDouble())),
                tan(Math.toRadians(fov[1].toDouble())),
                tan(Math.toRadians(fov[2].toDouble())),
                tan(Math.toRadians(fov[3].toDouble()))
            ).toFloat()

            val positions = FloatArray(GRID_SIZE * GRID_SIZE * 2)
            val uvs = FloatArray(GRID_SIZE * GRID_SIZE * 2)
            var vi = 0
            for (row in 0 until GRID_SIZE) {
                val v = row.toFloat() / (GRID_SIZE - 1)
                val ndcY = 1f - 2f * v
                for (col in 0 until GRID_SIZE) {
                    val u = col.toFloat() / (GRID_SIZE - 1)
                    val ndcX = 2f * u - 1f

                    // Undistorted NDC -> tan-angle space -> apply inverse distortion -> back to NDC.
                    val tanX = ndcX * maxTanAngle
                    val tanY = ndcY * maxTanAngle
                    val distorted = distortion.distortInverse(tanX, tanY)
                    val outX = (distorted[0] / maxTanAngle).coerceIn(-1f, 1f)
                    val outY = (distorted[1] / maxTanAngle).coerceIn(-1f, 1f)

                    positions[vi] = outX
                    positions[vi + 1] = outY
                    uvs[vi] = u
                    uvs[vi + 1] = 1f - v
                    vi += 2
                }
            }

            val indices = ShortArray((GRID_SIZE - 1) * (GRID_SIZE - 1) * 6)
            var ii = 0
            for (row in 0 until GRID_SIZE - 1) {
                for (col in 0 until GRID_SIZE - 1) {
                    val topLeft = (row * GRID_SIZE + col).toShort()
                    val topRight = (row * GRID_SIZE + col + 1).toShort()
                    val bottomLeft = ((row + 1) * GRID_SIZE + col).toShort()
                    val bottomRight = ((row + 1) * GRID_SIZE + col + 1).toShort()
                    indices[ii++] = topLeft; indices[ii++] = bottomLeft; indices[ii++] = topRight
                    indices[ii++] = topRight; indices[ii++] = bottomLeft; indices[ii++] = bottomRight
                }
            }

            return DistortionMesh(positions, uvs, indices, isRightEye)
        }

        private fun createOesTexture(): Int {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            return textures[0]
        }

        private fun createProgram(vs: String, fs: String): Int {
            fun compile(type: Int, source: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
                val status = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
                check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(shader) }
                return shader
            }
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(p) }
            return p
        }
    }

    /** Holds one eye's distortion-warped vertex grid and its per-frame transformed UVs. */
    private class DistortionMesh(
        positions: FloatArray,
        private val baseUvs: FloatArray,
        indices: ShortArray,
        private val isRightEye: Boolean
    ) {
        val positionBuffer: FloatBuffer = ByteBuffer.allocateDirect(positions.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(positions); position(0) }
        val uvBuffer: FloatBuffer = ByteBuffer.allocateDirect(baseUvs.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(baseUvs); position(0) }
        val indexBuffer: ShortBuffer = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(indices); position(0) }
        val indexCount = indices.size

        private val viewUv = FloatArray(baseUvs.size)
        private val transformedUv = FloatArray(baseUvs.size)

        /**
         * ARCore's transformCoordinates2d maps VIEW_NORMALIZED (on-screen, display-rotated)
         * coordinates to TEXTURE_NORMALIZED (camera OES texture) coordinates for the current
         * frame's display geometry. We feed it this eye's half of the full view (left half of
         * the screen for the left eye, right half for the right eye) and sample the returned
         * texture UVs directly.
         */
        fun updateTransformedUvs(frame: Frame) {
            var i = 0
            while (i < baseUvs.size) {
                val u = baseUvs[i]
                viewUv[i] = if (isRightEye) 0.5f + u * 0.5f else u * 0.5f
                viewUv[i + 1] = baseUvs[i + 1]
                i += 2
            }
            try {
                frame.transformCoordinates2d(
                    Coordinates2d.VIEW_NORMALIZED, viewUv,
                    Coordinates2d.TEXTURE_NORMALIZED, transformedUv
                )
                uvBuffer.position(0)
                uvBuffer.put(transformedUv)
                uvBuffer.position(0)
            } catch (_: Exception) {
                // Fall back to the untransformed half-UVs if the frame isn't ready for this call.
                uvBuffer.position(0)
                uvBuffer.put(viewUv)
                uvBuffer.position(0)
            }
        }
    }

    companion object {
        private const val TAG = "CardboardStereoView"
        private const val GRID_SIZE = 20
    }
}
