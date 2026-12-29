package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.view.Display
import android.hardware.display.DisplayManager
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        var active: SkydiveForeground? = null
            private set
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private var start = 0L
    private var warnedStorage=false
    internal fun memoryUsage(usage:MemoryUsage) {
        if(active !== this) return
        if(usage.nearLimit && !warnedStorage) {
            warnedStorage=true
            Toast.makeText(this,"${usage.warning} is at least 90% full. Check Memory.",Toast.LENGTH_LONG).show()
        }
    }
    private val history by lazy { SessionHistory(this) }
    private lateinit var report: SessionReport
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: SkydivePeer? = null
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end(cause = "Screen off")
    }
    private val displays by lazy { getSystemService(DisplayManager::class.java)!! }
    private val power by lazy { getSystemService(PowerManager::class.java)!! }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java)!! }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) end(cause = "Display removed")
        }
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) checkScreen()
        }
    }
    // Screen-off is normally immediate. Also stop on doze/lock, even during
    // startup or a network outage when no new frames or commands arrive.
    private fun checkScreen(): Boolean {
        if (active !== this) return false
        val stop = runCatching {
            SessionLimit.screenStop(power.isInteractive, keyguard.isKeyguardLocked,
                displays.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON)
        }.getOrElse { "Could not verify screen state" }
        if (stop != null) end(cause = stop)
        return stop == null
    }
    private val screenWatch = object : Runnable {
        override fun run() {
            if (checkScreen()) main.postDelayed(this, 1000L)
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        if (access == null || task == null || projection == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val fresh = intent.getBooleanExtra("fresh_once",false)
        val note = intent.getBooleanExtra(SessionNote.EXTRA,false)
        val restoring = MemoryVault.enabled(this) && task.isEmpty() && !fresh
        if (task.isNotEmpty() || (note && !restoring)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val limit = SessionLimit.durationMs(intent.getIntExtra(SessionLimit.EXTRA, 0), transport.getLong("skydiveCallMs"))
        val limitLabel = if (limit == null) "Until screen off or lock" else "${limit / 60_000L} min limit"
        val notice = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("Joyride Community · Sharing screen and microphone")
            .setContentText("$limitLabel · Tap to stop sharing and control")
            .setOnlyAlertOnce(true).setContentIntent(stop).setOngoing(true)
        val notification = notice.build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        start = SystemClock.elapsedRealtime()
        report = SessionReport(System.currentTimeMillis(), limitLabel)
        history.begin(report)
        active = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            displays.registerDisplayListener(displayListener, main)
            if (!checkScreen()) return START_NOT_STICKY
            main.postDelayed(screenWatch, 1000L)
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"), keepAwake = limit != null)
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            peer = SkydivePeer(this, task, projection, captureSize(), fresh, note).also { it.start() }
            main.postDelayed(deadline, if (restoring) 35_000L else handshake.toLong())
            if (limit != null) {
                if (limit > 60_000L) main.postDelayed({
                    if (active === this) {
                        Toast.makeText(this, "Joyride ends in 1 minute", Toast.LENGTH_LONG).show()
                    }
                }, limit - 60_000L)
                val remaining = limit - (SystemClock.elapsedRealtime() - start)
                main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) }, maxOf(0L, remaining))
            }
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    internal fun modelReady(): Boolean = checkScreen()

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        report = report.copy(connected = true)
        controls?.connected(voice)
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
        observe()
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    private var paused = false
    internal fun linkChanged(connected: Boolean) {
        if (!checkScreen() || paused != connected) return
        report = if (connected) report.copy(recoveries = report.recoveries + 1)
            else report.copy(drops = report.drops + 1)
        paused = !connected
        interruptInput()
        Toast.makeText(this, if (connected) "Joyride reconnected" else "Joyride reconnecting…",
            Toast.LENGTH_SHORT).show()
    }

    fun interruptInput() {
        controls?.cancelInkDrag()
        generation = if (paused || target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    fun frame(epoch: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        count++
        return true
    }

    internal fun scrollSignal(window: Int, at: Long, dx: Int, dy: Int) {
        if (!paused && window == target?.id && (dx != 0 || dy != 0)) controls?.onScroll(at)
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            controls?.cancelInkDrag()
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        if (paused || !checkScreen()) return done(false)
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) {
            return done(false)
        }
        controls?.editInput(method,p,w,h)?.let { handled ->
            return done(handled)
        }
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(SkydiveEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false,
            cause: String? = null) {
        if (active !== this) return
        val why = when {
            timedOut -> "Joyride timer expired"
            cause != null -> cause
            reason == null -> "Stopped manually"
            else -> reason.trim()
        }
        val completed = report.copy(end = why, elapsedMs = SystemClock.elapsedRealtime() - start)
        active = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        peer?.close()
        history.finish(completed)
        gesture?.cancel()
        unregisterReceiver(locked)
        runCatching { displays.unregisterDisplayListener(displayListener) }
        val pillShown = try {
            (reason != null || cause != null) && !accessDenied &&
                controls?.showEndPill("Joyride ended · " + completed.summary) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show end message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied()
            // We sent the user home for startup. Don't interrupt another app
            // if they moved on while waiting for the server.
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("Joyride", "Could not return to Joyride") }
        } else MainActivity.update("")
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(cause = "Joyride service destroyed"); super.onDestroy() }
}
