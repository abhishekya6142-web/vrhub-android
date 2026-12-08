package com.vrhub.app.spatial

import android.app.Activity
import android.content.pm.PackageManager
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Session

/**
 * ARCore lifecycle owner for Phone AR and 6DoF Cardboard.
 *
 * Stop/unbind CameraX before resuming this session: Android camera access is exclusive.
 * Call updateFrame() from the GL/render thread, not from the UI thread.
 */
class ArCoreSessionController(private val activity: Activity) {
    private var session: Session? = null
    private var installRequested = false
    // Must be set via session.setCameraTextureName() before the first resume(); ARCore ignores
    // a texture id set after the session is already running.
    private var pendingCameraTextureId: Int? = null

    // Last-known state, for on-screen debugging without logcat access. Read from the GL thread.
    @Volatile var lastStatus: String = "not started"
        private set

    val isRunning: Boolean get() = session != null

    /** Call before start(), once the GL context (and its OES texture) exists. */
    fun setCameraTexture(textureId: Int) {
        pendingCameraTextureId = textureId
        session?.setCameraTextureName(textureId)
    }

    fun start(onReady: () -> Unit, onError: (String) -> Unit) {
        if (activity.checkSelfPermission(android.Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            lastStatus = "no camera permission"
            onError("Camera permission is required.")
            return
        }

        try {
            when (ArCoreApk.getInstance().requestInstall(activity, !installRequested)) {
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                    installRequested = true
                    lastStatus = "waiting for ARCore install (check Play Store prompt)"
                    return
                }
                ArCoreApk.InstallStatus.INSTALLED -> Unit
            }

            val newSession = Session(activity)
            pendingCameraTextureId?.let { newSession.setCameraTextureName(it) }
            val config = Config(newSession).apply {
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                focusMode = Config.FocusMode.AUTO
            }
            newSession.configure(config)
            newSession.resume()
            session = newSession
            lastStatus = "session running"
            onReady()
        } catch (error: Exception) {
            lastStatus = "start failed: ${error.javaClass.simpleName}: ${error.message}"
            onError(error.localizedMessage ?: "ARCore could not start.")
        }
    }

    fun updateFrame(): Frame? {
        val s = session
        if (s == null) {
            lastStatus = "no session"
            return null
        }
        return try {
            val frame = s.update()
            lastStatus = "tracking=${frame.camera.trackingState}"
            frame
        } catch (error: Exception) {
            lastStatus = "update() threw: ${error.javaClass.simpleName}: ${error.message}"
            null
        }
    }

    fun createAnchor(hit: HitResult): Anchor = hit.createAnchor()

    fun pause() {
        try { session?.pause() } catch (_: Exception) { }
    }

    fun resume(onError: (String) -> Unit) {
        try {
            session?.resume()
        } catch (error: Exception) {
            onError(error.localizedMessage ?: "ARCore could not resume.")
        }
    }

    fun close() {
        try { session?.close() } catch (_: Exception) { }
        session = null
    }
}
