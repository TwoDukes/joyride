package inc.`fun`.joyride.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** A single queue owns the JS heap. The peer can only supply data, never source. */
internal class SkydiveCalls(
    context: Context, private val send: (String) -> Unit,
    private val activate: (String) -> Unit, private val end: (Outcome) -> Unit,
    private val dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
) : AutoCloseable {
    enum class Outcome(val label: String) {
        FINISHED("Session ended"),
        FAILED("Session protocol error"),
        PROBE_CREATED("Startup test · creation received · stopped before capture"),
        ENGINE_INIT("Protocol runtime initialization failed"),
        ENGINE_FRAME("Protocol runtime failed on frame"),
        ENGINE_EVENT("Protocol runtime failed on message"),
        ENGINE_INPUT("Protocol runtime failed on input interruption"),
        ENGINE_OTHER("Protocol runtime failed on local callback"),
        ACCESS_DENIED("Skydive access denied"),
        HANGUP("Skydive requested hangup"),
        STOP_COMMAND("Skydive sent a stop command"),
        SERVER_CLOSED("Server closed the session"),
        UNEXPECTED_CLOSE("Unexpected server closure"),
        HANDSHAKE_TIMEOUT("Connection timed out"),
        RECOVERY_TIMEOUT("Reconnect timed out after 15 seconds"),
        SAFETY_STOP("Safety check stopped the session"),
        SAFETY_BLOCKED("Safety check · blocked"),
        SAFETY_CANCELLED("Safety check · cancelled"),
        SAFETY_UNAVAILABLE("Safety check · unavailable"),
        SAFETY_INVALID("Safety check · missing or unknown result"),
        SAFETY_OVERLAP("Safety check · overlapping checks"),
        SAFETY_MISSING("Safety check · no matching start"),
        SAFETY_MISMATCH("Safety check · ID mismatch"),
        MEMORY_UNCONFIRMED("Memory unconfirmed · stopped before sharing"),
        MEMORY_CONFLICT("Memory revision conflict"),
        MEMORY_STORAGE("Memory update could not be saved"),
        MEMORY_VALIDATION("Memory update failed validation"),
        MEMORY_BACKLOG("Memory save queue full"),
        MEMORY_LIMIT("Memory update exceeded local limits"),
        STARTUP_LIMIT("Startup data full · Start fresh once keeps saved memory"),
        TASK_LIMIT("Task count full · Start fresh once keeps saved memory"),
        FILE_LIMIT("File count full · Start fresh once keeps saved memory"),
        MEMORY_ARCHIVE("History page request or transfer unsupported"),
        MEMORY_TIMEOUT("History transfer timed out"),
        MEMORY_INVALID("Invalid or incomplete memory update"),
        COMMAND_LIMIT("Command tracking limit reached"),
        UNSUPPORTED_EVENT("Unsupported session event"),
        SERVICE_ERROR("Skydive reported an error")
    }
    @Volatile var pageSender:((Int,Boolean)->Boolean)? = null
    @Volatile var memory: MemoryState? = null
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Skydive-protocol") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val main = Handler(Looper.getMainLooper())
    private val alarms = mutableMapOf<Long, Runnable>()
    private var js: QuickJs? = null
    private lateinit var pump: ByteArray
    private var current = ""
    @Volatile private var closed = false

    init {
        scope.launch {
            try {
                val engine = QuickJs.create(worker)
                js = engine
                // JS permits only one outstanding write. No engine objects cross
                // the IO boundary. Replies re-enter through the normal serial pump.
                engine.function("sendHistoryPage") { args ->
                    val index=(args[0] as Number).toInt()
                    val binary=args.getOrNull(1) as? Boolean
                    if (closed || binary == null) false else pageSender?.invoke(index,binary) == true
                }
                engine.function("commitMemory") { args ->
                    val raw = args[0] as String
                    val id = (args[1] as Number).toLong()
                    val store = memory
                    if (closed || store == null) false else {
                        scope.launch(Dispatchers.IO) write@{
                            if (closed) return@write
                            val result = try {
                                val before = store.revision
                                val receipt = store.process(JSONObject(raw))
                                if (store.revision > before) {
                                    val usage = store.usage
                                    main.post { if (!closed) (context as? SkydiveForeground)?.memoryUsage(usage) }
                                }
                                receipt.toString()
                            } catch (_: Exception) { "" }
                            if (!closed) post("reply",result,id)
                        }
                        true
                    }
                }
                engine.function("randomUUID") { UUID.randomUUID().toString() }
                engine.function("takeMessage") { current }
                engine.function("utf8Size") { (it[0] as String).toByteArray().size }
                engine.function("activate") { args ->
                    val model = args.getOrNull(0) as? String ?: ""
                    if (!closed) main.post { if (!closed) activate(model) }
                    Unit
                }
                engine.function("endCall") { args ->
                    val outcome = if (args[1] == true) Outcome.ACCESS_DENIED else
                        Outcome.values().firstOrNull { it.name == args.getOrNull(2) }
                            ?: if (args[0] == true) Outcome.FAILED else Outcome.FINISHED
                    val failure=memory?.failure
                    val reason=when {
                        failure==null || outcome!=Outcome.MEMORY_STORAGE -> outcome
                        failure.issue.storage -> Outcome.MEMORY_STORAGE
                        failure.issue==MemoryIssue.STARTUP_LIMIT -> Outcome.STARTUP_LIMIT
                        failure.issue==MemoryIssue.TASK_LIMIT -> Outcome.TASK_LIMIT
                        failure.issue==MemoryIssue.FILE_LIMIT -> Outcome.FILE_LIMIT
                        failure.issue in setOf(MemoryIssue.SIZE,MemoryIssue.ROW_LIMIT) -> Outcome.MEMORY_LIMIT
                        else -> Outcome.MEMORY_VALIDATION
                    }
                    if (!closed) main.post {
                        end(reason)
                    }
                    Unit
                }
                engine.function("sendMessage") { if (!closed) send(it[0] as String) }
                engine.function("alarm") { args ->
                    val id = (args[0] as Number).toLong()
                    val task = Runnable { post("alarm", id = id) }
                    alarms[id] = task
                    main.postDelayed(task, (args[1] as Number).toLong())
                    Unit
                }
                engine.function("cancelAlarm") { args ->
                    alarms.remove((args[0] as Number).toLong())?.let { main.removeCallbacks(it) }
                    Unit
                }
                engine.function("dispatch") { args ->
                    val id = (args[0] as Number).toLong()
                    val method = args[1] as String
                    val params = JSONObject(args[2] as String)
                    main.post { if (!closed) dispatch(method, params) { post("reply", it, id) } }
                    Unit
                }
                fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
                // Node imports are supplied by the embedded host in peer.mjs.
                val code = listOf("commands", "android", "session", "peer").joinToString("\n") { name ->
                    asset("skydive/$name.mjs").lineSequence().filterNot { it.startsWith("import ") }
                        .joinToString("\n") { it.removePrefix("export ") }
                }
                engine.evaluate<Unit>("const timing = " + asset("skydive/timing.json") + ";\n" + code + "\nvoid 0;")
                pump = engine.compile("pump()", "message.js")
            } catch (e: Exception) {
                android.util.Log.e("Joyride", "Protocol initialization failed " + e.javaClass.simpleName)
                main.post { end(Outcome.ENGINE_INIT) }
            }
        }
    }

    fun post(type: String, value: Any? = null, id: Long = 0) {
        if (closed) return
        scope.launch {
            if (closed) return@launch
            if (type == "alarm") alarms.remove(id)
            current = JSONObject().put("type", type).put("value", value).put("id", id).toString()
            try { js?.evaluate<Unit>(pump) }
            catch (_: Exception) {
                val phase = when(type) {
                    "frame" -> Outcome.ENGINE_FRAME
                    "event" -> Outcome.ENGINE_EVENT
                    "interrupt" -> Outcome.ENGINE_INPUT
                    else -> Outcome.ENGINE_OTHER
                }
                main.post { end(phase) }
            }
            finally { current = "" }
        }
    }

    override fun close() {
        closed = true
        pageSender = null
        scope.launch {
            alarms.values.forEach { main.removeCallbacks(it) }
            js?.close()
            worker.close()
        }
    }
}
