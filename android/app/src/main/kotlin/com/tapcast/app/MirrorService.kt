package com.tapcast.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioAttributes
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/**
 * Screen mirroring: captures the screen (and the sound the phone plays), encodes it, serves it as
 * a live stream and tells the TV over DLNA to play that stream.
 */
class MirrorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var venc: MediaCodec? = null
    private var aenc: MediaCodec? = null
    private var record: AudioRecord? = null
    private var server: MirrorServer? = null
    private var device: DlnaCaster.Device? = null
    private var wake: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var playedUrl = ""
    private var playedMime = ""
    private var wifiLock: WifiManager.WifiLock? = null
    private var renderer: StretchRenderer? = null
    private val lines = ArrayList<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirror("Stopped")
            return START_NOT_STICKY
        }
        if (intent == null || running) return START_NOT_STICKY
        running = true
        instance = this
        val name = intent.getStringExtra("name") ?: "TV"
        val notification = buildNotification(this, name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        val dev = DlnaCaster.Device(
            name,
            intent.getStringExtra("controlUrl") ?: "",
            intent.getStringExtra("serviceType") ?: "",
            intent.getStringExtra("renderUrl")?.takeIf { it.isNotEmpty() },
            intent.getStringExtra("renderType")?.takeIf { it.isNotEmpty() },
        )
        device = dev
        val code = intent.getIntExtra("resultCode", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data")
        val hls = intent.getStringExtra("format") == "hls"
        val quality = intent.getStringExtra("quality") ?: "balanced"
        val stretch = intent.getStringExtra("fill") == "stretch"
        val keepScreen = intent.getBooleanExtra("keepScreen", true)
        status("starting", "Starting…")
        thread(name = "mirror-start") {
            try {
                begin(code, data!!, dev, hls, quality, stretch, keepScreen)
            } catch (e: Throwable) {
                stopMirror(e.message ?: "Could not start mirroring", error = true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopMirror("Stopped")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopMirror("Stopped")
        super.onDestroy()
    }

    private fun log(text: String) {
        synchronized(lines) {
            lines.add(text)
            while (lines.size > 12) lines.removeAt(0)
        }
        DlnaCaster.emitExternal(mapOf("type" to "mirror", "log" to text))
    }

    private fun status(s: String, message: String, extra: Map<String, Any?> = emptyMap()) {
        val m = mutableMapOf<String, Any?>("type" to "mirror", "status" to s, "message" to message)
        m.putAll(extra)
        if (s == "starting" || s == "streaming" || s == "lost") lastStatus = m else lastStatus = null
        DlnaCaster.emitExternal(m)
    }

    private fun begin(resultCode: Int, data: Intent, dev: DlnaCaster.Device, hls: Boolean, quality: String, stretch: Boolean, keepScreen: Boolean) {
        // The TV is used for the screen now, not for a queue.
        try {
            DlnaCaster.stopNow()
        } catch (e: Exception) {
            // nothing was playing
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tapcast:mirror").apply { acquire(4 * 60 * 60 * 1000L) }
        keepScreenOn(keepScreen)
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifi.createWifiLock(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "tapcast:mirror",
            ).apply { acquire() }
        } catch (e: Exception) {
            log("Wi-Fi lock not available")
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data) ?: throw IllegalStateException("Screen recording was not allowed")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopMirror("Screen recording ended")
            }
        }, handler)

        // The picture sent to the TV is always wide (16:9), so turning the phone sideways fills it.
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var sw: Int
        var sh: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            sw = b.width(); sh = b.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            sw = dm.widthPixels; sh = dm.heightPixels
        }
        val dpi = resources.displayMetrics.densityDpi
        val w = when (quality) { "low" -> 960; "high" -> 1920; else -> 1280 }
        val h = w * 9 / 16
        val bitrate = when (quality) { "low" -> 2_000_000; "high" -> 8_000_000; else -> 4_000_000 }
        val fps = if (quality == "low") 24 else 30

        // audio first, so the stream description is right
        var hasAudio = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(maxOf(min * 2, 16384))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    record = rec
                    hasAudio = true
                } else {
                    rec.release()
                }
            } catch (e: Throwable) {
                log("No phone sound: ${e.message}")
            }
        } else {
            log("No phone sound (permission or Android version)")
        }

        val mux = TsMuxer(hasAudio, SAMPLE_RATE, 2)
        val srv = MirrorServer(hls, if (quality == "low") 1000 else 2000) { log(it) }
        server = srv
        mux.sink = { bytes, key -> srv.push(bytes, key) }
        srv.start()

        // video encoder
        val v = createVideoEncoder(w, h, bitrate, fps)
        venc = v
        val surface = v.createInputSurface()
        v.start()
        var target = surface
        var vw = w
        var vh = h
        if (stretch) {
            // the phone screen as it is, stretched over the whole wide picture
            val k = minOf(1.0, 1280.0 / maxOf(sw, sh))
            vw = ((sw * k).toInt() / 2) * 2
            vh = ((sh * k).toInt() / 2) * 2
            val r = StretchRenderer(surface, vw, vh, w, h)
            r.start()
            renderer = r
            target = r.input
        }
        display = proj.createVirtualDisplay(
            "tapcast-mirror", vw, vh, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, handler,
        )
        thread(name = "mirror-video") { drainVideo(v, mux) }

        if (hasAudio) {
            val a = MediaCodec.createEncoderByType("audio/mp4a-latm")
            val af = MediaFormat.createAudioFormat("audio/mp4a-latm", SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            a.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            a.start()
            aenc = a
            record!!.startRecording()
            thread(name = "mirror-audio") { pumpAudio(record!!, a, mux) }
        }

        log("Picture ${w}x$h ${if (stretch) "stretched" else "fitted"}, ${bitrate / 1000} kbit/s, ${if (hasAudio) "with sound" else "no sound"}")

        val ip = DlnaCaster.localAddressFor(dev)
        val url = "http://$ip:${srv.port}/live.${if (hls) "m3u8" else "ts"}"
        log("Sending $url")
        val mime = if (hls) "application/vnd.apple.mpegurl" else "video/mp2t"
        playedUrl = url
        playedMime = mime
        DlnaCaster.playUrl(dev, url, "Phone screen", mime)
        status("streaming", "Mirroring to ${dev.name}")
        monitor(dev, srv)
    }

    /** Keeps the phone's screen on (dimmed) while mirroring; can be changed while it runs. */
    fun keepScreenOn(on: Boolean) {
        try {
            screenLock?.let { if (it.isHeld) it.release() }
            screenLock = null
            if (on) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "tapcast:mirror-screen")
                    .apply { acquire(4 * 60 * 60 * 1000L) }
            }
        } catch (e: Exception) {
            log("Could not keep the screen on")
        }
    }

    private fun createVideoEncoder(w: Int, h: Int, bitrate: Int, fps: Int): MediaCodec {
        fun fmt(rich: Boolean) = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (rich) {
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
            }
        }
        for (rich in listOf(true, false)) {
            val c = MediaCodec.createEncoderByType("video/avc")
            try {
                c.configure(fmt(rich), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return c
            } catch (e: Exception) {
                c.release()
            }
        }
        throw IllegalStateException("This phone cannot encode the screen")
    }

    private fun drainVideo(c: MediaCodec, mux: TsMuxer) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val i = c.dequeueOutputBuffer(info, 100_000)
                if (i < 0) continue
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        synchronized(mux) { mux.setCsd(bytes) }
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        synchronized(mux) { mux.video(bytes, info.presentationTimeUs, key) }
                    }
                }
                c.releaseOutputBuffer(i, false)
            }
        } catch (e: Exception) {
            if (running) stopMirror("Video stopped: ${e.message}", error = true)
        }
    }

    private fun pumpAudio(rec: AudioRecord, c: MediaCodec, mux: TsMuxer) {
        val pcm = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        var samples = 0L
        var base = -1L
        try {
            while (running) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                if (base < 0) base = System.nanoTime() / 1000
                val ii = c.dequeueInputBuffer(20_000)
                if (ii >= 0) {
                    val ib = c.getInputBuffer(ii)!!
                    ib.clear()
                    ib.put(pcm, 0, n)
                    c.queueInputBuffer(ii, 0, n, base + samples * 1_000_000L / SAMPLE_RATE, 0)
                    samples += n / 4
                }
                while (true) {
                    val oi = c.dequeueOutputBuffer(info, 0)
                    if (oi < 0) break
                    val ob = c.getOutputBuffer(oi)
                    if (ob != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        ob.position(info.offset)
                        ob.get(bytes)
                        synchronized(mux) { mux.audio(bytes, info.presentationTimeUs) }
                    }
                    c.releaseOutputBuffer(oi, false)
                }
            }
        } catch (e: Exception) {
            if (running) log("Sound stopped: ${e.message}")
        }
    }

    /** Watches the box: tells the truth when it drops, and sends the stream again if it stopped. */
    private fun monitor(dev: DlnaCaster.Device, srv: MirrorServer) {
        thread(name = "mirror-monitor") {
            var ticks = 0
            var silent = 0
            var stopped = 0
            var retries = 0
            var lastRetry = 0L
            while (running) {
                try {
                    Thread.sleep(2000)
                } catch (e: InterruptedException) {
                    return@thread
                }
                ticks++
                val state = DlnaCaster.transportOf(dev)
                val extra = mapOf("clients" to srv.clientCount(), "kb" to srv.sent / 1024, "tv" to state, "requests" to srv.requests)
                if (state == null) {
                    silent++
                    if (silent >= 3) status("lost", "Lost contact with ${dev.name}. Waiting for it…", extra)
                    if (silent >= 30) {
                        stopMirror("${dev.name} disconnected", error = true)
                        return@thread
                    }
                    continue
                }
                silent = 0
                val idle = state == "STOPPED" || state == "NO_MEDIA_PRESENT"
                if (!idle) {
                    stopped = 0
                    retries = 0
                    status("streaming", "Mirroring to ${dev.name}", extra)
                } else if (ticks > 3) {
                    stopped++
                    status("lost", "${dev.name} is not playing the screen", extra)
                    val now = System.currentTimeMillis()
                    if (stopped >= 2 && now - lastRetry > 8000) {
                        if (retries >= 3) {
                            stopMirror("${dev.name} stopped playing", error = true)
                            return@thread
                        }
                        retries++
                        lastRetry = now
                        stopped = 0
                        log("The box stopped. Sending the stream again ($retries)")
                        try {
                            DlnaCaster.playUrl(dev, playedUrl, "Phone screen", playedMime)
                        } catch (e: Exception) {
                            log("Could not reach the box: ${e.message}")
                        }
                    }
                }
                if (ticks == 6 && srv.requests == 0) {
                    log("The box has not asked for the stream yet (state: $state)")
                }
            }
        }
    }

    fun stopMirror(reason: String, error: Boolean = false) {
        if (!running) return
        running = false
        val dev = device
        thread(name = "mirror-stop") {
            try { dev?.let { DlnaCaster.stopDevice(it) } } catch (e: Exception) { /* ignore */ }
        }
        try { display?.release() } catch (e: Exception) { /* ignore */ }
        try { record?.stop() } catch (e: Exception) { /* ignore */ }
        try { record?.release() } catch (e: Exception) { /* ignore */ }
        try { venc?.stop() } catch (e: Exception) { /* ignore */ }
        try { venc?.release() } catch (e: Exception) { /* ignore */ }
        try { aenc?.stop() } catch (e: Exception) { /* ignore */ }
        try { aenc?.release() } catch (e: Exception) { /* ignore */ }
        try { projection?.stop() } catch (e: Exception) { /* ignore */ }
        server?.stop()
        try { renderer?.release() } catch (e: Exception) { /* ignore */ }
        try { wifiLock?.release() } catch (e: Exception) { /* ignore */ }
        try { wake?.release() } catch (e: Exception) { /* ignore */ }
        try { screenLock?.let { if (it.isHeld) it.release() } } catch (e: Exception) { /* ignore */ }
        renderer = null; wifiLock = null; display = null; record = null; venc = null; aenc = null; projection = null; server = null
        status(if (error) "error" else "stopped", reason)
        if (instance === this) instance = null
        handler.post {
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelf()
        }
    }

    companion object {
        private const val ACTION_STOP = "com.tapcast.app.MIRROR_STOP"
        private const val CHANNEL_ID = "mirror"
        private const val NOTIFICATION_ID = 4242
        private const val SAMPLE_RATE = 44100
        @Volatile var instance: MirrorService? = null
        @Volatile var lastStatus: Map<String, Any?>? = null

        @Suppress("UNCHECKED_CAST")
        fun start(context: Context, resultCode: Int, data: Intent, args: Map<String, Any?>) {
            val dev = (args["device"] as? Map<String, Any?>) ?: emptyMap()
            val i = Intent(context, MirrorService::class.java)
                .putExtra("resultCode", resultCode)
                .putExtra("data", data)
                .putExtra("name", dev["name"] as? String)
                .putExtra("controlUrl", dev["controlUrl"] as? String)
                .putExtra("serviceType", dev["serviceType"] as? String)
                .putExtra("renderUrl", dev["renderUrl"] as? String)
                .putExtra("renderType", dev["renderType"] as? String)
                .putExtra("format", args["format"] as? String ?: "ts")
                .putExtra("quality", args["quality"] as? String ?: "balanced")
                .putExtra("fill", args["fill"] as? String ?: "fit")
                .putExtra("keepScreen", args["keepScreen"] as? Boolean ?: true)
            ContextCompat.startForegroundService(context, i)
        }

        fun keepScreen(on: Boolean) {
            instance?.keepScreenOn(on)
        }

        fun stop(context: Context) {
            val s = instance
            if (s != null) s.stopMirror("Stopped") else lastStatus = null
        }

        private fun buildNotification(context: Context, name: String): Notification {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))
            }
            val stop = PendingIntent.getService(
                context, 31, Intent(context, MirrorService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val open = PendingIntent.getActivity(
                context, 32, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_tapcast)
                .setContentTitle("Mirroring your screen")
                .setContentText("Showing on $name")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .build()
        }
    }
}
