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
    private var timeline = ContextLog(false,false)
    internal fun memoryUsage(usage:MemoryUsage, elapsedMs:Long=0) {
        if(active === this) timeline.memoryUsage(usage,elapsedMs)
    }
    internal fun memoryFailure(failure:MemoryFailure) {
        if(active === this) timeline.memoryFailure(failure)
    }
    internal fun event(tag:String,n:Long = -1) {
        if(active === this) timeline.event(SystemClock.elapsedRealtime()-start,tag,n)
    }
    private val history by lazy { SessionHistory(this) }
    private lateinit var report: SessionReport
    private var limitLabel = "10 min limit"
    private var fastest = false
    private lateinit var notice: Notification.Builder
    private var stopAt = Long.MAX_VALUE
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
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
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
        if (intent?.action == "mark_context") {
            if (active === this) {
                event("MARK")
                Toast.makeText(this,"Context loss marked",Toast.LENGTH_SHORT).show()
            } else if (active == null) stopSelf(startId)
            return START_NOT_STICKY
        }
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
        val seconds = intent.getIntExtra(ModelSpeed.EXTRA, 0)
        fastest = seconds != 0
        val probe = intent.getIntExtra("startup_test",0)
        val resumeHistory=intent.getBooleanExtra("resume_history",false)
        if (resumeHistory && (probe!=0 || fastest || task.isNotEmpty() || !MemoryVault.enabled(this))) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (probe !in 0..4 || (probe != 0 && (fastest || task.isNotEmpty()))) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (fastest && (seconds !in ModelSpeed.caps || task.isNotEmpty())) {
            stopSelf()
            return START_NOT_STICKY
        }
        val limit = if (probe != 0) handshake.toLong() else if (fastest) ModelSpeed.duration(seconds) else
            SessionLimit.durationMs(intent.getIntExtra(SessionLimit.EXTRA, 0), transport.getLong("skydiveCallMs"))
        limitLabel = when {
            probe != 0 -> "Startup test · " + listOf("", "baseline", "history only", "empty snapshot only", "history + empty snapshot")[probe]
            fastest -> "Fastest test · " + ModelSpeed.capLabel(seconds)
            limit == null -> "No local timer"
            else -> "${limit / 60_000L} min limit"
        }
        notice = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(if (fastest) "Requesting Fastest" else "Joyride · Default request")
            .setContentText(if (probe!=0) "$limitLabel · Tap to stop test" else "$limitLabel · Tap to stop sharing and control")
            .setOnlyAlertOnce(true).setContentIntent(stop).setOngoing(true)
        val detailed=MemoryVault.prefs(this).getBoolean("diagnostics",false)
        timeline=ContextLog(detailed || probe != 0,probe == 0 && task.isEmpty() && !fastest && MemoryVault.enabled(this))
        val marker=detailed && probe == 0 && MemoryVault.prefs(this).getBoolean("marker",false)
        if(marker) {
            val mark=PendingIntent.getService(this, 1, Intent(this,javaClass).setAction("mark_context"),
                PendingIntent.FLAG_IMMUTABLE)
            notice.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,
                "Lost context",mark).build())
        }
        val note = notice.build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        start = SystemClock.elapsedRealtime()
        report = SessionReport(System.currentTimeMillis(), limitLabel)
        if (detailed && probe == 0) timeline.event(0, if(marker) "WITH_BUTTON" else "LOG_ONLY")
        history.begin(report)
        active = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            displays.registerDisplayListener(displayListener, main)
            if (!checkScreen()) return START_NOT_STICKY
            main.postDelayed(screenWatch, 1000L)
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"), keepAwake = limit != null && !fastest)
            controls?.record("--- session / ms ---")
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            if (fastest) {
                stopAt = start + requireNotNull(limit)
                controls?.speed("Fastest · checking")
            }
            peer = SkydivePeer(this, task, projection, captureSize(), fastest, probe, resumeHistory).also { it.start() }
            main.postDelayed(deadline, handshake.toLong())
            diagnostic(limitLabel)
            if (limit != null && probe == 0) {
                if (limit > 60_000L) main.postDelayed({
                    if (active === this) {
                        diagnostic("one minute left")
                        Toast.makeText(this, "Joyride ends in 1 minute", Toast.LENGTH_LONG).show()
                    }
                }, limit - 60_000L)
                val remaining = limit - (SystemClock.elapsedRealtime() - start)
                main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) }, maxOf(0L, remaining))
            }
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    internal fun modelReady(label: String): Boolean {
        if (!checkScreen()) return false
        if (fastest && SystemClock.elapsedRealtime() >= stopAt) {
            end(getString(R.string.pill_timeout), timedOut = true)
            return false
        }
        report = report.copy(limit = "$limitLabel · $label")
        diagnostic(label)
        if (fastest) controls?.speed("Fastest test · sd-ultrafast")
        runCatching {
            getSystemService(NotificationManager::class.java)!!.notify(1, notice.setContentTitle(label).build())
        }
        return true
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        report = report.copy(connected = true)
        event("CONNECTED")
        diagnostic("connected")
        controls?.connected(voice)
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
        observe()
        Log.i("Joyride", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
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
        interruptInput("TARGET")
    }

    private var paused = false
    internal fun linkChanged(connected: Boolean) {
        if (!checkScreen() || paused != connected) return
        report = if (connected) report.copy(recoveries = report.recoveries + 1)
            else report.copy(drops = report.drops + 1)
        event(if(connected) "RECOVER" else "DROP")
        paused = !connected
        interruptInput("LINK_INPUT")
        diagnostic(if (connected) "peer recovered" else "peer disconnected")
        Toast.makeText(this, if (connected) "Joyride reconnected" else "Joyride reconnecting…",
            Toast.LENGTH_SHORT).show()
    }

    fun interruptInput(reason:String="INPUT") {
        event(reason)
        controls?.cancelInkDrag()
        swipeAt = -1L
        generation = if (paused || target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        timeline.frame(SystemClock.elapsedRealtime()-start)
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Joyride", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    // A matching accessibility event is supporting evidence only. Some renderers
    // never send one. Limit the trace to one signal per swipe to avoid log floods.
    private var swipeAt = -1L
    private var swipeWindow = -1
    private val noScrollSignal = Runnable {
        if (swipeAt >= 0) diagnostic("no scroll event in 1s")
        swipeAt = -1L
    }
    internal fun scrollSignal(window: Int, at: Long, dx: Int, dy: Int) {
        if (window != target?.id || paused) return
        if (dx != 0 || dy != 0) controls?.onScroll(at)
        if (swipeAt < 0 || window != swipeWindow) return
        val elapsed = at - swipeAt
        if (elapsed !in 0L..1000L) return
        swipeAt = -1L
        main.removeCallbacks(noScrollSignal)
        diagnostic("view scrolled +${elapsed}ms delta=$dx,$dy")
    }

    internal fun diagnostic(message: String) {
        if (active === this) controls?.record(message)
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
        val window = target ?: run { diagnostic("blocked: no target"); return done(false) }
        if (p.optLong("input_window", -1) != generation || w == 0) {
            diagnostic("blocked: window/frame g$generation")
            return done(false)
        }
        controls?.editInput(method,p,w,h)?.let { handled ->
            if (!handled) diagnostic("blocked during ink edit")
            return done(handled)
        }
        if (method == "drag" || method == "click") {
            main.removeCallbacks(noScrollSignal)
            swipeAt = if (method == "drag") SystemClock.uptimeMillis() else -1L
            if (swipeAt >= 0) main.postDelayed(noScrollSignal, 1000L)
            swipeWindow = window.id
            diagnostic("$method g$generation ${w}x$h")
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
        timeline.finish(SystemClock.elapsedRealtime()-start)
        val completed = report.copy(end = why, contextLog = timeline.summary(), elapsedMs = SystemClock.elapsedRealtime() - start)
        diagnostic("end / $why")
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
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", "$message · $count usable frames · peak $peak in one second")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(cause = "Joyride service destroyed"); super.onDestroy() }
}
