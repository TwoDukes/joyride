package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.AnnotationToolbar
import inc.`fun`.joyride.skydive.SessionHistory
import inc.`fun`.joyride.skydive.SessionLimit
import inc.`fun`.joyride.skydive.ModelSpeed
import inc.`fun`.joyride.skydive.MemoryVault
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    // Only the state-checked loopback request can authenticate the user.
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) {}
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingMinutes = 0
    private var pendingFastest = 0
    private var pendingProbe = 0
    private var pendingHistory = false
    private val sessions by lazy { SessionHistory(this) }
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        if (pendingStart) {
            pendingMinutes = state?.getInt(SessionLimit.EXTRA) ?: 0
            pendingFastest = state?.getInt(ModelSpeed.EXTRA) ?: 0
            pendingHistory = state?.getBoolean("resume_history") == true
            pendingProbe = state?.getInt("startup_test") ?: 0
        }
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !login.signedIn -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        if (pendingStart) {
            out.putInt(SessionLimit.EXTRA, pendingMinutes)
            out.putInt(ModelSpeed.EXTRA, pendingFastest)
            out.putInt("startup_test",pendingProbe)
            out.putBoolean("resume_history",pendingHistory)
        }
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                if (live) SkydiveForeground.active?.end() else startVoice()
            }, ::options) { browse(Uri.parse("https://discord.gg/qYBbGmwBhr")) }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> { unwrapped = true; show(Page.WELCOME) }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if (page == Page.SIGN_IN && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !login.signedIn && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "I'm powered by ChatGPT"
                if (finishingLogin) view.show(title, getString(R.string.sharing_notice), "Finishing sign-in…", busy = true)
                else if (signing) view.show(title, "Finish sign-in in your browser, then return here.",
                    if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                else view.show(title,
                    signInError ?: getString(R.string.sharing_notice),
                    if (login.signedIn) "Continue" else "Sign in with ChatGPT")
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if (accessDenied && !live) {
                    if (!awaitingLogin || signing || signInError != null) {
                        return view.showAccessDenied(signing, finishingLogin, browserUrl != null, signInError, ::signIn)
                    }
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                val recent = if (!live && !pendingStart && status.isEmpty()) sessions.read().firstOrNull() else null
                val showReport = recent != null && !(offerWidget && recent.end == "Stopped manually")
                view.show(live, pendingStart, if (showReport) "Last session · " + recent?.summary else status,
                    if (offerWidget) ::addWidget else null, if (showReport) ::sessionHistory else null)
            }
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: ActivityNotFoundException) {
                // The browser may have changed since the capability check.
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private fun signIn() {
        val switching = page == Page.HOME && accessDenied
        if (!switching && login.signedIn) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri ->
                    withContext(Dispatchers.Main) {
                        browserUrl = uri
                        awaitActivity().openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        browserUrl = null
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        Unit
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                signing = false
                finishingLogin = false
                browserUrl = null
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) android.util.Log.w("Joyride", "Sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            Toast.makeText(this, getString(R.string.controls_hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice(pendingMinutes, pendingFastest, pendingProbe, pendingHistory)
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun copyReport(text:String) {
        val clip = ClipData.newPlainText("Joyride session",text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true)
        }
        getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
    }

    private fun sessionHistory() {
        val items = sessions.read()
        AlertDialog.Builder(this).setTitle("Session history · newest first")
            .setMessage(items.joinToString("\n\n") { it.details() }.ifEmpty { "No sessions recorded yet" })
            .setPositiveButton("Close", null)
            .apply {
                if (items.isNotEmpty()) {
                    setNeutralButton("Copy latest") { _, _ -> copyReport(items.first().details()) }
                    setNegativeButton("Clear") { _, _ -> sessions.clear(); refresh() }
                }
            }.show()
    }

    private fun speedPicker() {
        val choices = arrayOf("Default · saved session length") +
            ModelSpeed.caps.map { "Fastest · " + ModelSpeed.capLabel(it) }
        var seconds = 0
        AlertDialog.Builder(this).setTitle("Model speed for one session")
            .setSingleChoiceItems(choices, 0) { _, i -> seconds = ModelSpeed.caps.getOrNull(i-1) ?: 0 }
            .setPositiveButton("Continue") { _, _ ->
                if (seconds == 0) startVoice()
                else AlertDialog.Builder(this).setTitle("Test Fastest on Pro 500?")
                    .setMessage("Experimental · " + ModelSpeed.capLabel(seconds) +
                        " including startup. Fastest can use 10× the credits of Default. Background listening counts.\n\n" +
                        "Joyride will request sd-ultrafast and stop if the server does not report that model. " +
                        "A model name cannot verify speed or billing. This choice is never saved.")
                    .setPositiveButton("Start test") { _, _ -> startVoice(fastestSeconds = seconds) }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun resumeHistoryOnce() {
        if(live || pendingStart || signing || !MemoryVault.enabled(this)) return
        val p=MemoryVault.prefs(this)
        val dialog=AlertDialog.Builder(this).setTitle("Resume last history once")
        if(!p.getBoolean("checkpoint",false)) {
            dialog.setMessage("Use regular Start with Native memory on and wait for a new save on this build. Then stop and try here within eight hours.")
                .setPositiveButton("OK",null).show()
            return
        }
        dialog.setMessage("Start a Default voice call using the previous history ID and checkpoint at revision "+
            p.getLong("revision",0)+"? Skydive may recall prior activity. The last save must be under eight hours old. "+
            "A mismatch stops startup. Regular Start sends the saved snapshot under a new history ID.")
            .setPositiveButton("Resume once") { _,_ -> startVoice(resumeHistory=true) }
            .setNegativeButton("Cancel",null).show()
    }

    private fun memoryOptions() {
        if(live || pendingStart || signing) return
        val p=MemoryVault.prefs(this)
        val enabled=MemoryVault.enabled(this)
        val revision=p.getLong("revision",0)
        val saved="Revision $revision · ${p.getInt("tasks",0)} tasks · ${p.getInt("files",0)} files"
        val usage=if(p.contains("bytes")) "\n"+p.getInt("items",0)+" history items · "+
            ((p.getInt("bytes",0)+1023)/1024)+" of 8192 KiB" else ""
        AlertDialog.Builder(this).setTitle("Native memory · experimental")
            .setMessage("$saved$usage\n\nRegular voice sessions, including widget and tile starts, will send saved task state to Skydive. Fastest tests stay separate.\n\n" +
                "Task requests, summaries, text history, actions, opaque history records and task files may contain private information. " +
                "Stored encrypted on this device until you clear them or sign out. No photo or audio attachments.\n\n"+
                "A rejected or unconfirmed request stops startup. Matching a revision cannot prove recall. Disable to use normal sessions without sending saved state.")
            .setPositiveButton(if(enabled) "Disable" else "Enable") { _,_ ->
                if(!live && !pendingStart) {
                    p.edit().putBoolean("enabled",!enabled).apply()
                    Toast.makeText(this,if(enabled) "Memory off · state retained" else "Memory test enabled",Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Erase") { _,_ ->
                AlertDialog.Builder(this).setMessage("Delete local task memory and disable it? This cannot be undone. Session diagnostics are separate.")
                    .setPositiveButton("Erase") { _,_ ->
                        if(!live && !pendingStart) {
                            val diagnostics=p.getBoolean("diagnostics",false)
                            val marker=p.getBoolean("marker",false)
                            val cleared=runCatching { MemoryVault.erase(this) }.isSuccess
                            p.edit().putBoolean("diagnostics",diagnostics).putBoolean("marker",marker).apply()
                            Toast.makeText(this,if(cleared) "Task memory cleared" else "Could not clear memory",Toast.LENGTH_SHORT).show()
                        }
                    }.setNegativeButton("Cancel",null).show()
            }.setNegativeButton("Close",null).show()
    }

    private fun testStartup() {
        val choices = arrayOf("Baseline", "History only", "Empty snapshot only", "History + empty snapshot")
        val tests=sessions.read().filter { it.limit.startsWith("Startup test ·") }.take(4)
        AlertDialog.Builder(this).setTitle("Test startup once")
            .apply {
                if(tests.isNotEmpty()) setNeutralButton("Copy last ${tests.size}") { _,_ ->
                    copyReport(tests.joinToString("\n\n") { it.details() })
                }
            }
            .setItems(choices) { _, i ->
                AlertDialog.Builder(this).setTitle(choices[i])
                    .setMessage("Makes one Default connection and stops at the creation reply or an error. Android still asks for sharing permission. This test never starts screen or microphone capture or sends saved tasks. It may use credits. See Session history for the result.")
                    .setPositiveButton("Run once") { _, _ -> startVoice(probe=i+1) }
                    .setNegativeButton("Cancel",null).show()
            }.setNegativeButton("Cancel",null).show()
    }

    private fun contextOptions() {
        val p=MemoryVault.prefs(this)
        val initial=when {
            !p.getBoolean("diagnostics",false) -> 0
            p.getBoolean("marker",false) -> 2
            else -> 1
        }
        var selected=initial
        AlertDialog.Builder(this).setTitle("Context diagnostics")
            .setSingleChoiceItems(arrayOf("Off","Log only","Log + Lost context button"),initial) { _,i -> selected=i }
            .setPositiveButton("Save") { _,_ ->
                p.edit().putBoolean("diagnostics",selected!=0).putBoolean("marker",selected==2).apply()
                if(selected==2 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),725)
            }.setNeutralButton("About") { _,_ ->
                AlertDialog.Builder(this).setMessage("Records connection, frame and check timing, message types, error categories, command batches, stop commands and available window and revision numbers. No screenshots or message text. See Session history → Copy latest.\n\nTo mark a lapse, use Lost context in the expanded notification. Tapping the notification body stops the call.")
                    .setPositiveButton("Back") { _,_ -> contextOptions() }.show()
            }.setNegativeButton("Cancel",null).show()
    }

    private fun options(anchor: View) {
        if (live || pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add("Session history").setOnMenuItemClickListener { sessionHistory(); true }
        val memoryLabel = if(MemoryVault.enabled(this)) "On" else "Off"
        val prefs = MemoryVault.prefs(this)
        val diagLabel = if(!prefs.getBoolean("diagnostics",false)) "Off"
            else if(prefs.getBoolean("marker",false)) "Log + button" else "Log only"
        options.menu.add("Native memory · $memoryLabel").setOnMenuItemClickListener { memoryOptions(); true }
        if (MemoryVault.enabled(this)) options.menu.add("Resume last history once")
            .setOnMenuItemClickListener { resumeHistoryOnce(); true }
        options.menu.add("Context diagnostics · $diagLabel").setOnMenuItemClickListener { contextOptions(); true }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (packageName == "inc.fun.joyride.diagpersonal" || applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            val trace = getSharedPreferences("gesture_diag", MODE_PRIVATE)
            options.menu.add("Test startup once").setOnMenuItemClickListener { testStartup(); true }
            options.menu.add("Model speed · Start once").setOnMenuItemClickListener { speedPicker(); true }
            val saved = defaultMinutes
            options.menu.add("Session length · " + SessionLimit.label(saved)).setOnMenuItemClickListener {
                val choices = SessionLimit.options.map {
                    if (it == SessionLimit.INFINITE) "Infinite · no local timer" else SessionLimit.label(it)
                }
                var selected = saved
                AlertDialog.Builder(this).setTitle("Session length · screen off or lock always stops sharing")
                    .setSingleChoiceItems(choices.toTypedArray(), SessionLimit.options.indexOf(saved)) { _, index ->
                        selected = SessionLimit.options[index]
                    }
                    .setPositiveButton("Save as default") { _, _ ->
                        trace.edit().putInt(SessionLimit.DEFAULT_KEY, selected).apply()
                        Toast.makeText(this, "Default saved · " + SessionLimit.label(selected), Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("Start once") { _, _ -> startVoice(selected) }
                    .setNegativeButton("Cancel", null).show()
                true
            }
            fun duration(name: String, key: String, fallback: Int) {
                val times = intArrayOf(3, 5, 10, 20, 0)
                val labels = arrayOf("3 seconds", "5 seconds", "10 seconds", "20 seconds", "Manual only")
                val i = times.indexOf(trace.getInt(key, fallback)).let { if (it < 0) times.indexOf(fallback) else it }
                options.menu.add("$name · " + labels[i]).setOnMenuItemClickListener {
                    AlertDialog.Builder(this).setTitle("Clear " + name.lowercase() + " after")
                        .setSingleChoiceItems(labels, i) { dialog, index ->
                            trace.edit().putInt(key, times[index]).apply()
                            dialog.dismiss()
                        }.show()
                    true
                }
            }
            duration("Text captions", "caption_seconds", 5)
            duration("Drawings", "stroke_seconds", 0)
            val toolbar = trace.getBoolean(AnnotationToolbar.KEY, AnnotationToolbar.DEFAULT)
            options.menu.add(if (toolbar) "Hide Edit/Clear toolbar" else "Show Edit/Clear toolbar")
                .setOnMenuItemClickListener {
                    trace.edit().putBoolean(AnnotationToolbar.KEY, !toolbar).apply()
                    true
                }
            options.menu.add("Experiments").setOnMenuItemClickListener {
                val labels = arrayOf("Shorter swipes near edges", "Clear ink on scroll", "Partial stroke eraser")
                val keys = arrayOf("inset_scroll", "clear_on_scroll", "partial_erase")
                val values = BooleanArray(keys.size) { trace.getBoolean(keys[it], false) }
                AlertDialog.Builder(this).setTitle("Experiments for next session")
                    .setMultiChoiceItems(labels, values) { _, index, checked -> values[index] = checked }
                    .setPositiveButton("Save") { _, _ ->
                        val changes = trace.edit()
                        keys.forEachIndexed { index, key -> changes.putBoolean(key, values[index]) }
                        changes.apply()
                    }.setNegativeButton("Cancel", null).show()
                true
            }
            val enabled = trace.getBoolean("enabled", false)
            options.menu.add(if (enabled) "Disable gesture diagnostics" else "Enable gesture diagnostics")
                .setOnMenuItemClickListener {
                    trace.edit().putBoolean("enabled", !enabled).apply()
                    true
                }
            options.menu.add("Gesture history").setOnMenuItemClickListener {
                val history = trace.getString("history", "").orEmpty()
                val rows = history.lines().asReversed()
                AlertDialog.Builder(this).setTitle("Gesture history · newest first")
                    .setMessage(rows.joinToString("\n").ifBlank { "No events yet" })
                    .setPositiveButton("Close", null)
                    .apply {
                        if (history.isNotBlank()) setNeutralButton("Copy all") { _, _ ->
                            val clip = ClipData.newPlainText("Joyride gesture history",
                                "Joyride Diagnostics · oldest first · session time in ms\n" + history)
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                            getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
                        }
                    }
                    .setNegativeButton("Clear") { _, _ -> trace.edit().remove("history").apply() }
                    .show()
                true
            }
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            awaitingLogin = false
            login.signOut()
            sessions.clear()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private val defaultMinutes: Int
        get() = SessionLimit.savedMinutes(getSharedPreferences("gesture_diag", MODE_PRIVATE)
            .getInt(SessionLimit.DEFAULT_KEY, SessionLimit.DEFAULT_MINUTES))

    private fun startVoice(minutes: Int = defaultMinutes, fastestSeconds: Int = 0, probe:Int = 0, resumeHistory:Boolean = false) {
        if (page != Page.HOME || accessDenied || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!login.signedIn) return show(Page.SIGN_IN)
        pendingMinutes = minutes
        pendingFastest = fastestSeconds
        pendingProbe = probe
        pendingHistory = resumeHistory
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && login.signedIn && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else startForegroundService(Intent(this, SkydiveForeground::class.java)
                .putExtra("projection", data).putExtra("task", "").putExtra(SessionLimit.EXTRA, pendingMinutes)
                .putExtra(ModelSpeed.EXTRA, pendingFastest).putExtra("startup_test", pendingProbe)
                .putExtra("resume_history",pendingHistory))
        }
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        private var finishingLogin = false
        private var signing = false
        private var browserUrl: Uri? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
