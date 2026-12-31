package com.slimdash.satellite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.Camera
import android.media.CamcorderProfile
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import com.slimdash.satellite.esphome.BinarySensorEntity
import com.slimdash.satellite.esphome.CameraEntity
import com.slimdash.satellite.esphome.Entity
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.NumberEntity
import com.slimdash.satellite.esphome.NumberMode
import com.slimdash.satellite.esphome.SelectEntity
import com.slimdash.satellite.esphome.SwitchEntity
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Front camera (or the only one), off by default: motion detection on small preview frames, a motion sensor and
 * still images for Home Assistant. Uses the old Camera API, the same code from Android 4.4 to 16.
 * Frames stay in memory; they leave the device only when Home Assistant asks for an image, or while someone watches
 * the live video, open to the local network as long as the camera is on (see [RtspServer]).
 */
@Suppress("DEPRECATION")
class CameraSensor(
    private val context: Context,
    private val settings: Settings,
    private val sound: SoundSensor,
    private val log: (LogLevel, String) -> Unit,
) {
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var camera: Camera? = null
    private var cameraId = -1
    /** The resolution asked when the camera was opened; [width] and [height] are what the lens could give. */
    private var openedFor = ""
    private var texture: SurfaceTexture? = null
    private var width = 0
    private var height = 0

    /** Last frame (NV21), for the still image. */
    private val frameLock = Object()
    private var lastFrame: ByteArray? = null
    private var lastFrameAt = 0L
    /** Until then Home Assistant shows the camera live: frames are kept at its pace. */
    @Volatile private var liveUntil = 0L
    /** Until then a live view is open in Home Assistant (not a mere still image): it gets the chosen resolution. */
    @Volatile private var viewedUntil = 0L

    private var previous: IntArray? = null
    private var analysedAt = 0L
    private var openedAt = 0L
    private var videoDueAt = 0L
    /** Turned picture of the video, reused: up to 3 MB. */
    private var turnBuffer = ByteArray(0)

    /** How the device is held, as a screen rotation in degrees; -1 until the accelerometer tells. */
    @Volatile private var held = -1

    /** Runs with the camera. Lying flat, the device keeps the last known orientation. */
    private val holding = object : OrientationEventListener(context.applicationContext) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            val quarter = (degrees + 45) / 90 % 4 * 90
            val off = abs(degrees - quarter).let { minOf(it, 360 - it) }
            if (off <= 30) held = (360 - quarter) % 360 // between two orientations: no change
        }
    }

    /** What Android declares; some wall panels declare a camera they do not have, see [proven]. */
    val hasCamera: Boolean get() = Camera.getNumberOfCameras() > 0

    /** The camera has given a real picture, now or in the past: only then does Home Assistant hear about it. */
    private val proven: Boolean get() = settings.isKnown(motion.objectId)

    /** The trial at start is over (or was not possible): see [changed]. */
    @Volatile private var tried = false

    private val motion = BinarySensorEntity(entityMeta("motion", R.string.ha_motion, deviceClass = "motion"))

    private val image = CameraEntity(entityMeta("camera", R.string.ha_camera), paceMs = LIVE_MS, onLive = { viewed() }) { snapshot() }

    private val enabled = SwitchEntity(
        entityMeta("camera_enabled", R.string.ha_camera_enabled, icon = "mdi:webcam", category = EntityCategory.CONFIG)
    ) { on -> settings.cameraEnabled = on; changed() }

    private val wake = SwitchEntity(
        entityMeta("wake_on_camera_motion", R.string.ha_wake_on_camera_motion, icon = "mdi:motion-sensor", category = EntityCategory.CONFIG)
    ) { on -> settings.wakeOnCameraMotion = on; if (on) settings.cameraEnabled = true; changed() }

    private val sensitivity = NumberEntity(
        entityMeta("motion_sensitivity", R.string.ha_motion_sensitivity, icon = "mdi:tune-variant", category = EntityCategory.CONFIG),
        min = 1f, max = 100f, step = 1f, unit = "%", mode = NumberMode.SLIDER,
    ) { v -> settings.motionSensitivity = v.toInt(); changed() }

    private val fps = NumberEntity(
        entityMeta("webcam_fps", R.string.ha_webcam_fps, icon = "mdi:speedometer", category = EntityCategory.CONFIG),
        min = 1f, max = 15f, step = 1f, unit = "fps", mode = NumberMode.SLIDER,
    ) { v -> settings.webcamFps = v.toInt(); changed() }

    private val lens = SelectEntity(
        entityMeta("camera_lens", R.string.ha_camera_lens, icon = "mdi:camera-flip", category = EntityCategory.CONFIG), listOf(FRONT, BACK)
    ) { v -> settings.cameraBack = v == BACK; changed() }

    private val resolution = SelectEntity(
        entityMeta("webcam_resolution", R.string.ha_webcam_resolution, icon = "mdi:image-size-select-large", category = EntityCategory.CONFIG),
        resolutions()
    ) { v -> settings.webcamResolution = v; changed() }

    private val soundSwitch = SwitchEntity(
        entityMeta("camera_sound", R.string.ha_camera_sound, icon = "mdi:microphone", category = EntityCategory.CONFIG)
    ) { on -> settings.cameraSound = on; changed() }

    /** Both on the camera thread; null while nobody watches. */
    private var encoder: VideoEncoder? = null
    private var encoderRetryAt = 0L
    private var soundOn = false

    private val video: RtspServer = RtspServer(log, { SoundSensor.RATE.takeIf { soundWanted() } },
        { handler.post { encoder?.askKeyFrame() } }) { count ->
        SatelliteBus.webcamViewers = count
        SatelliteBus.onMain { SatelliteBus.display?.webcamChanged() }
        handler.post { followSound() }
        // The chosen resolution is for the viewers; back to the default one a little after, as a viewer may come back.
        handler.removeCallbacks(followViewers)
        handler.postDelayed(followViewers, if (count == 0) LENS_BACK_MS else 0)
    }

    private val followViewers = Runnable { if (camera != null && reopenNeeded()) changed() }

    /** Home Assistant asks for the next picture of a live view (network thread). */
    private fun viewed() {
        val now = SystemClock.elapsedRealtime()
        val starts = now >= viewedUntil
        viewedUntil = now + VIEWED_FOR_MS
        if (starts) handler.post(viewStarts)
        handler.removeCallbacks(viewEnds)
        handler.postDelayed(viewEnds, VIEWED_FOR_MS + 100)
    }

    private val viewStarts = Runnable { if (camera != null && reopenNeeded()) changed() }
    private val viewEnds = Runnable { if (camera != null && reopenNeeded()) changed() }

    private fun reopenNeeded() = cameraId != pickCamera() || openedFor != wantedResolution()

    fun addTo(server: EspHomeServer) {
        if (!hasCamera) return
        val others = arrayListOf<Entity>(image, enabled, wake, sensitivity, fps, resolution)
        if (hasBothLenses()) others.add(lens)
        if (sound.hasMicrophone) others.add(soundSwitch)
        server.addOnceKnown(settings, motion, others)
    }

    /** Before the server starts: gives a camera not proven yet the time to do so. */
    fun awaitTrial() {
        if (!hasCamera || !permitted()) return
        val until = SystemClock.elapsedRealtime() + TRIAL_MS
        while (!proven && !tried && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
    }

    fun start() {
        // Called on the main thread (menu, permission): the work goes to the camera thread.
        SatelliteBus.cameraChangedLocally = { changed() }
        changed()
    }

    fun stop() {
        SatelliteBus.cameraChangedLocally = null
        handler.removeCallbacksAndMessages(null)
        handler.post { video.stop(); stopEncoder(); sound.listen(null); close() }
        thread.quitSafely()
    }

    /** Settings or permission changed: open or close the camera. */
    fun changed() {
        handler.post {
            enabled.publish(settings.cameraEnabled)
            wake.publish(settings.wakeOnCameraMotion)
            sensitivity.publish(settings.motionSensitivity.toFloat())
            fps.publish(settings.webcamFps.toFloat())
            resolution.publish(settings.webcamResolution)
            lens.publish(if (settings.cameraBack) BACK else FRONT)
            soundSwitch.publish(settings.cameraSound)
            val run = settings.cameraEnabled && hasCamera
            if (run && !permitted()) {
                log(LogLevel.WARN, "Camera: the camera permission is missing; it is asked on the tablet")
                SatelliteBus.onMain { SatelliteBus.display?.askPermissions() }
            }
            if (settings.cameraSound && settings.cameraEnabled && sound.hasMicrophone && !sound.permitted()) {
                log(LogLevel.WARN, "Camera: the microphone permission is missing; it is asked on the tablet")
                SatelliteBus.onMain { SatelliteBus.display?.askPermissions() }
            }
            if (soundWanted() != soundOn) { // a viewer reads once whether there is sound: they come back
                soundOn = soundWanted()
                followSound()
                video.disconnectAll()
            }
            // The other lens was chosen, or another resolution is needed.
            if (camera != null && reopenNeeded()) close()
            // Off, but never proven and already allowed: opened just long enough to get a picture, which is not kept.
            val trial = !run && hasCamera && !proven && !tried && permitted()
            if (run && permitted() || trial) open() else {
                close()
                publishMotion(if (run) null else false)
            }
            handler.removeCallbacks(endTrial)
            if (trial) handler.postDelayed(endTrial, TRIAL_MS)
            serveVideo(run && permitted())
        }
    }

    private val endTrial = Runnable { tried = true; changed() }

    private fun serveVideo(on: Boolean) {
        handler.removeCallbacks(serveAgain)
        if (!on) { video.stop(); return stopEncoder() }
        try { video.start() } catch (e: java.io.IOException) {
            log(LogLevel.WARN, "Video: port ${RtspServer.PORT} unavailable ($e): new try in ${SERVE_RETRY_MS / 1000} s")
            handler.postDelayed(serveAgain, SERVE_RETRY_MS)
        }
    }

    private val serveAgain = Runnable { serveVideo(settings.cameraEnabled && permitted()) }

    // ---- Live video (camera thread) ----

    private fun soundWanted() = settings.cameraSound && sound.hasMicrophone && sound.permitted()

    /** The microphone runs for the video only while someone watches. */
    private var soundTap: SoundTap? = null

    private fun followSound() {
        val wanted = soundWanted() && video.watched
        if (wanted == (soundTap != null)) return
        val old = soundTap
        soundTap = if (wanted) SoundTap() else null
        sound.listen(soundTap?.let { tap -> { pcm, n, pts -> tap.samples(pcm, n, pts) } })
        old?.stop()
    }

    private inner class SoundTap {
        private var aac: AudioEncoder? = null
        private var stopped = false

        @Synchronized fun samples(pcm: ShortArray, count: Int, ptsUs: Long) {
            if (stopped) return
            val a = aac ?: AudioEncoder(SoundSensor.RATE) { data, pts -> video.sound(data, pts) }.also { aac = it }
            a.encode(pcm, count, ptsUs)
        }

        @Synchronized fun stop() { stopped = true; aac?.stop(); aac = null }
    }

    private fun film(data: ByteArray, now: Long) {
        if (now < encoderRetryAt || openedFor != wantedResolution()) return // the camera is about to change size
        val degrees = imageRotation()
        val w = if (degrees % 180 == 0) width else height
        val h = if (degrees % 180 == 0) height else width
        encoder?.let {
            if (it.width != w || it.height != h) { // the device was turned, or another resolution
                stopEncoder()
                video.disconnectAll()
                return
            }
        }
        try {
            val e = encoder ?: VideoEncoder(w, h, settings.webcamFps, { nals, key, pts -> video.video(nals, key, pts) }) { error ->
                handler.post { encoderFailed(error) }
            }.also { encoder = it; log(LogLevel.INFO, "Video encoder: ${it.name}, ${w}x$h") }
            e.encode(upright(data, width, height, degrees, reuse = true), System.nanoTime() / 1000)
        } catch (e: Exception) { encoderFailed(e) }
    }

    private fun encoderFailed(e: Exception) {
        log(LogLevel.WARN, "Video encoder stopped ($e): new try in ${ENCODER_RETRY_MS / 1000} s")
        encoderRetryAt = SystemClock.elapsedRealtime() + ENCODER_RETRY_MS
        stopEncoder()
        video.disconnectAll()
    }

    private fun stopEncoder() {
        encoder?.stop()
        encoder = null
        video.forget()
        turnBuffer = ByteArray(0)
    }

    fun permitted() = Build.VERSION.SDK_INT < 23 ||
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ---- Camera (camera thread) ----

    private fun open() {
        if (camera != null) return
        handler.removeCallbacks(retry)
        try {
            cameraId = pickCamera()
            val cam = Camera.open(cameraId)
            val params = cam.parameters
            openedFor = wantedResolution()
            val (maxWidth, maxHeight) = openedFor.split('x').map { it.toInt() }
            val size = params.supportedPreviewSizes
                .filter { it.width <= maxWidth && it.height <= maxHeight }
                .maxByOrNull { it.width * it.height } ?: params.supportedPreviewSizes.minByOrNull { it.width * it.height }!!
            params.setPreviewSize(size.width, size.height)
            params.previewFormat = ImageFormat.NV21
            cam.parameters = params
            slowRate = IntArray(2).also { params.getPreviewFpsRange(it) } to params.previewFrameRate
            askedRate = 0
            width = size.width
            height = size.height
            val tex = SurfaceTexture(42) // never shown: the preview runs without a view
            texture = tex
            cam.setPreviewTexture(tex)
            val bufSize = width * height * 3 / 2
            repeat(2) { cam.addCallbackBuffer(ByteArray(bufSize)) }
            cam.setPreviewCallbackWithBuffer { data, c -> onFrame(data, c) }
            cam.setErrorCallback { error, _ ->
                log(LogLevel.WARN, "Camera error $error: reopening in a minute")
                handler.post { close(); handler.postDelayed(retry, RETRY_MS) }
            }
            cam.startPreview()
            camera = cam
            holding.enable()
            previous = null
            openedAt = SystemClock.elapsedRealtime()
            if (motion.value == null) publishMotion(false) // not "unknown" until something moves
            log(LogLevel.INFO, "Camera on (${if (isFront()) "front" else "back"}, ${width}x$height)")
        } catch (e: Exception) {
            log(LogLevel.WARN, "Camera unavailable ($e): new try in a minute")
            close()
            publishMotion(null)
            handler.postDelayed(retry, RETRY_MS)
        }
    }

    private val retry = Runnable { if (settings.cameraEnabled && permitted()) open() }

    private fun close() {
        handler.removeCallbacks(retry)
        camera?.let {
            try { it.setPreviewCallbackWithBuffer(null); it.stopPreview() } catch (_: Exception) {}
            it.release()
            log(LogLevel.INFO, "Camera off")
        }
        camera = null
        holding.disable()
        texture?.release()
        texture = null
        synchronized(frameLock) { lastFrame = null }
        previous = null
        // Nothing will end a motion in progress once the camera is closed (or opened again with another setting).
        handler.removeCallbacks(motionOff)
        motionOff.run()
    }

    /** The chosen one while someone watches, the video or in Home Assistant: motion detection and still images do with the default one. */
    private fun wantedResolution(): String = if (video.watched || SystemClock.elapsedRealtime() < viewedUntil) settings.webcamResolution else DEFAULT_RESOLUTION

    private fun pickCamera(): Int {
        val wanted = if (settings.cameraBack) Camera.CameraInfo.CAMERA_FACING_BACK else Camera.CameraInfo.CAMERA_FACING_FRONT
        return facings().indexOf(wanted).coerceAtLeast(0)
    }

    private fun isFront(): Boolean {
        val info = Camera.CameraInfo()
        Camera.getCameraInfo(cameraId, info)
        return info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
    }

    /** Rates of the camera when nobody watches, as it chose them itself. */
    private var slowRate = IntArray(2) to 0
    /** Pictures a second asked from the camera; 0 when it chooses. */
    private var askedRate = 0

    /**
     * In a dim room the camera slows down to get more light. While someone watches, not below [rate] pictures a second
     * when it can; the rest of the time it does as it likes, which is better for the motion detection and the load.
     */
    private fun setRate(cam: Camera, rate: Int) {
        askedRate = rate
        val on = rate > 0
        try {
            val p = cam.parameters
            val range = p.supportedPreviewFpsRange.orEmpty().filter { it[0] >= maxOf(rate, LIVE_FPS) * 1000 }.minWithOrNull(compareBy({ it[0] }, { -it[1] }))
            if (range != null) {
                val r = if (on) range else slowRate.first
                p.setPreviewFpsRange(r[0], r[1])
            } else { // old cameras: a fixed rate may be accepted instead
                val fixed = p.supportedPreviewFrameRates.orEmpty().filter { it >= maxOf(rate, LIVE_FPS) }.minOrNull() ?: return
                p.previewFrameRate = if (on) fixed else slowRate.second
            }
            cam.parameters = p
        } catch (e: RuntimeException) { log(LogLevel.DEBUG, "Camera: rate refused ($e)") }
    }

    private fun onFrame(data: ByteArray?, cam: Camera) {
        if (data == null) return
        if (!proven && isPicture(data)) {
            log(LogLevel.INFO, "The camera works: its entities are added")
            motion.publish(false)
        }
        if (!settings.cameraEnabled) { // the trial at start
            cam.addCallbackBuffer(data)
            if (proven && !tried) endTrial.run()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - analysedAt >= ANALYSE_MS) {
            analysedAt = now
            analyse(data)
        }
        // A little under the pace asked, so that the camera's own rhythm does not lower it.
        if (now - lastFrameAt >= if (now < liveUntil) LIVE_MS * 3 / 4 else ANALYSE_MS) {
            synchronized(frameLock) {
                val copy = lastFrame?.takeIf { it.size == data.size } ?: ByteArray(data.size)
                System.arraycopy(data, 0, copy, 0, data.size)
                lastFrame = copy
                lastFrameAt = now
                frameLock.notifyAll()
            }
        }
        if (video.watched && now >= videoDueAt) {
            // Due times follow each other, so that the camera's own rhythm does not lower the rate.
            val period = 1000L / settings.webcamFps
            videoDueAt = if (now - videoDueAt > period) now + period else videoDueAt + period
            film(data, now)
        } else if (encoder != null && !video.watched) stopEncoder()
        cam.addCallbackBuffer(data)
        val rate = if (video.watched) maxOf(settings.webcamFps, LIVE_FPS) else if (now < liveUntil) LIVE_FPS else 0
        if (rate != askedRate) setRate(cam, rate)
    }

    /** A real lens, even covered, gives some noise; a made-up camera gives one plain colour. */
    private fun isPicture(nv21: ByteArray): Boolean {
        val first = nv21[0]
        for (i in 0 until width * height step 7) if (nv21[i] != first) return true
        return false
    }

    /**
     * The luminance is averaged in a grid of cells; a cell "changed" when it moved more than the change of the whole
     * picture (a light turned on is not a motion). Motion when enough cells changed, as set by the sensitivity.
     */
    private fun analyse(nv21: ByteArray) {
        val cw = width / GRID_W
        val ch = height / GRID_H
        if (cw == 0 || ch == 0) return
        val step = maxOf(4, width / 160) // as many points whatever the resolution
        val grid = IntArray(GRID_W * GRID_H)
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0
            var n = 0
            var y = gy * ch
            while (y < (gy + 1) * ch) {
                var x = gx * cw
                val row = y * width
                while (x < (gx + 1) * cw) { sum += nv21[row + x].toInt() and 0xFF; n++; x += step }
                y += step
            }
            grid[gy * GRID_W + gx] = if (n > 0) sum / n else 0
        }
        val prev = previous
        previous = grid
        // The camera adjusts its exposure in the first seconds, and again when the screen goes black (its light
        // on the room is gone): not a motion.
        val now = SystemClock.elapsedRealtime()
        if (prev == null || now - openedAt < WARM_UP_MS || now - Screen.sleptAt < WARM_UP_MS) return
        // An exposure change scales the whole picture: the previous frame is scaled the same way before comparing.
        var luma = 0
        var prevLuma = 0
        for (i in grid.indices) { luma += grid[i]; prevLuma += prev[i] }
        val scale = if (prevLuma > 0) luma.toFloat() / prevLuma else 1f
        luma /= grid.size
        // In a dim room the picture is dark and a motion changes the luminance little: the threshold of a cell
        // follows the mean luminance of the picture, and the sensitivity lowers both thresholds.
        val s = settings.motionSensitivity.coerceIn(1, 100)
        val loose = 1f - s / 100f
        val cellDelta = maxOf(MIN_CELL_DELTA, luma * (0.04f + 0.16f * loose))
        var changed = 0
        for (i in grid.indices) if (abs(grid[i] - prev[i] * scale) > cellDelta) changed++
        val needed = maxOf(1, Math.round(grid.size * (0.005f + 0.08f * loose)))
        if (changed >= needed) {
            publishMotion(true)
            handler.removeCallbacks(motionOff)
            handler.postDelayed(motionOff, HOLD_MS)
            Screen.onCameraMotion(true)
        }
    }

    /** The first value is the proof that the camera exists, given by [onFrame] alone. */
    private fun publishMotion(on: Boolean?) { if (proven) motion.publish(on) }

    private val motionOff = Runnable {
        publishMotion(false)
        Screen.onCameraMotion(false)
    }

    // ---- Still image (any thread) ----

    /** JPEG of the last frame, turned upright; a black picture when the camera is off (Home Assistant waits for one). */
    private fun snapshot(): ByteArray? {
        val frame: ByteArray
        val w: Int
        val h: Int
        liveUntil = SystemClock.elapsedRealtime() + LIVE_FOR_MS
        synchronized(frameLock) {
            fun recent() = lastFrame?.takeIf { SystemClock.elapsedRealtime() - lastFrameAt <= 5000 }
            // The camera is starting, or changing lens: its first picture comes soon.
            val until = SystemClock.elapsedRealtime() + FIRST_FRAME_MS
            while (recent() == null && settings.cameraEnabled && permitted()) {
                val left = until - SystemClock.elapsedRealtime()
                if (left <= 0) break
                frameLock.wait(left)
            }
            val f = recent() ?: return black()
            frame = f.copyOf()
            w = width
            h = height
        }
        return jpeg(frame, w, h, 80)
    }

    /** [reuse]: only for the camera thread, as the turned picture then goes to a shared buffer. */
    private fun upright(frame: ByteArray, w: Int, h: Int, degrees: Int, reuse: Boolean = false): ByteArray {
        if (degrees == 0) return frame
        val dst = turnBuffer.takeIf { reuse && it.size == frame.size } ?: ByteArray(frame.size)
        if (reuse) turnBuffer = dst
        return rotate(frame, dst, w, h, degrees)
    }

    private fun jpeg(frame: ByteArray, w: Int, h: Int, quality: Int): ByteArray {
        val degrees = imageRotation()
        val turned = upright(frame, w, h, degrees)
        val tw = if (degrees % 180 == 0) w else h
        val th = if (degrees % 180 == 0) h else w
        val out = ByteArrayOutputStream(64 * 1024)
        YuvImage(turned, ImageFormat.NV21, tw, th, null).compressToJpeg(Rect(0, 0, tw, th), quality, out)
        return out.toByteArray()
    }

    /** Turns an NV21 picture clockwise by 90, 180 or 270 degrees: much lighter than through a Bitmap. */
    private fun rotate(src: ByteArray, dst: ByteArray, w: Int, h: Int, degrees: Int): ByteArray {
        turnPlane(src, dst, 0, w, h, degrees, 1)
        turnPlane(src, dst, w * h, w / 2, h / 2, degrees, 2) // colour: pairs of bytes, half the size
        return dst
    }

    private fun turnPlane(src: ByteArray, dst: ByteArray, offset: Int, w: Int, h: Int, degrees: Int, size: Int) {
        // Place in dst of the source's first pixel, and the steps for one pixel right and one row down.
        val first: Int; val right: Int; val down: Int
        when (degrees) {
            90 -> { first = h - 1; right = h; down = -1 }
            180 -> { first = w * h - 1; right = -1; down = -w }
            else -> { first = (w - 1) * h; right = -h; down = 1 }
        }
        var s = offset
        for (y in 0 until h) {
            var d = offset + (first + y * down) * size
            for (x in 0 until w) {
                dst[d] = src[s]
                if (size == 2) dst[d + 1] = src[s + 1]
                s += size
                d += right * size
            }
        }
    }

    private fun black(): ByteArray {
        val bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 50, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** Rotation that makes the camera's picture upright as the device is held, even when the screen does not turn. */
    private fun imageRotation(): Int {
        val info = Camera.CameraInfo()
        Camera.getCameraInfo(cameraId.coerceAtLeast(0), info)
        val screen = held.takeIf { it >= 0 } ?: screenRotation()
        return if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) (info.orientation + screen) % 360
        else (info.orientation - screen + 360) % 360
    }

    private fun screenRotation(): Int {
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        return when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    companion object {
        private const val FRONT = "Front"
        private const val BACK = "Back"
        /** Home Assistant showing the camera live. */
        private const val LIVE_FPS = 10
        private const val LIVE_MS = 1000L / LIVE_FPS
        private const val LIVE_FOR_MS = 2_000L
        /** Longer than the camera takes to open again: the next request comes only after a picture. */
        private const val VIEWED_FOR_MS = 6_000L
        private const val ENCODER_RETRY_MS = 10_000L
        private const val FIRST_FRAME_MS = 4_000L
        private const val LENS_BACK_MS = 3_000L
        private const val SERVE_RETRY_MS = 5_000L

        /** CAMERA_FACING_… of each camera, by number. */
        private fun facings(): List<Int> = (0 until Camera.getNumberOfCameras()).map { i ->
            Camera.CameraInfo().also { Camera.getCameraInfo(i, it) }.facing
        }

        const val DEFAULT_RESOLUTION = "640x480"

        /** The small ones work everywhere; the others when Android films at that size with a lens of the device. */
        fun resolutions(): List<String> {
            fun films(quality: Int) = (0 until Camera.getNumberOfCameras()).any { CamcorderProfile.hasProfile(it, quality) }
            return listOfNotNull("320x240", DEFAULT_RESOLUTION,
                "1280x720".takeIf { films(CamcorderProfile.QUALITY_720P) },
                "1920x1080".takeIf { films(CamcorderProfile.QUALITY_1080P) })
        }

        fun hasBothLenses() = facings().distinct().size > 1

        private const val GRID_W = 16
        private const val GRID_H = 12
        private const val MIN_CELL_DELTA = 3f
        private const val ANALYSE_MS = 500L
        private const val HOLD_MS = 10_000L
        private const val RETRY_MS = 60_000L
        private const val TRIAL_MS = 6000L
        private const val WARM_UP_MS = 5_000L
    }
}
