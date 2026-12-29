package inc.`fun`.joyride.skydive

/** Accept only local labels. No raw events, identifiers or input content in history. */
internal class ContextLog(private val detailed:Boolean, private val memory:Boolean) {
    private val recent=ArrayDeque<String>()
    private val markers=ArrayDeque<String>()
    private var calls=0
    private var stopCommands=0
    private var commandBatches=0
    private var collisions=0
    private var eligible=0L
    private val frameReasons=listOf("unknown frame issue","noninteger or unsafe ID","ID went backwards",
        "duplicate ID","invalid dimensions","missing payload","unexpected media type")
    private var checks=0
    private var checkAt:Long?=null
    private var state=if(memory) "requested" else "off"
    private var lastFrame:Long?=null
    private var saves=0
    private var head=0L
    private var deferred=0L
    private var pages=0L
    private var stream=""
    private var binaryParts=0L
    private var drained=false
    private var sent=0
    private var requests=0
    private var initialUsage:MemoryUsage?=null
    private var latestUsage:MemoryUsage?=null
    private var peakWrites=0L
    private var slowestSave=0L
    fun memoryUsage(usage:MemoryUsage, elapsedMs:Long=0) {
        if(!memory) return
        if(initialUsage==null) initialUsage=usage
        latestUsage=usage
        slowestSave=maxOf(slowestSave,elapsedMs)
    }
    private var lastRevision:Long?=null
    private var lastWindow:Long?=null
    private var firstFrame:Long?=null
    private var accepted:Long?=null
    private var lastMessage:String?=null
    private var messages=0
    private var firstMessage:Long?=null
    private var endedAt:Long?=null
    private val details=linkedSetOf<String>()
    fun memoryFailure(failure:MemoryFailure) {
        if (memory || detailed) details.add(failure.describe())
    }
    fun frame(ms:Long){ eligible++; if(firstFrame==null) firstFrame=ms; lastFrame=ms }
    fun finish(ms:Long){ endedAt=ms }

    // Numeric tags are paired with session.mjs and peer.mjs. Values never come from remote text.
    private val messageTypes=listOf("other","creation","input receipt","telemetry","commands","label",
        "check start","check result","memory update","tool call","service error","close","page request")
    private val failures=listOf("unclassified JS error","invalid JSON","invalid event","invalid input receipt",
        "invalid frame","frame already pending","geometry changed","frame sequence exhausted",
        "invalid identifier","invalid command update","invalid command batch","invalid ink preview",
        "unexpected typing preview","oversized typing command","command already ended","command conflict",
        "too many updates","command delivery paused","command already pending","stale picture","out-of-order command",
        "stream closed","session mismatch","missing answer","instruction not accepted","invalid call ID","invalid answer")
    private val fields=setOf("history","state_snapshot","state_revision","retention_days","remaining_items",
        "visible_count","submission_ids","wire_bytes","last_update_id","ids","resume","next_task_id","deferred_tasks","deferred_files","tasks","files","items",
        "id","kind","created","expires_at","task_ids","attachments","ciphertext","text","sequence",
        "item_sequence","last_item_sequence","payload","bytes","size","length","page_index","origin_revision",
        "checkpoint","version","memory","snapshot","revision","model","platform","input","audio","video","transport")
    private val issues=setOf("unsupported","unknown","unexpected","invalid","missing","required","forbidden",
        "maximum","too_long","too_large","exceeds","exceeded","limit","integer","array","string","object","format","duplicate","order",
        "empty","expected","positive","minimum","not_permitted","extra","not_allowed","unrecognized","not_enabled","unavailable","quota","rate_limit","server_error")

    private var noteStatus = ""
    fun event(ms:Long,tag:String,n:Long = -1) {
        if(!detailed && !memory) return
        val value=n.takeIf { it in 0..9007199254740991L }
        if(tag=="SAVE_DEPTH") { if(n in 1L..160L) peakWrites=maxOf(peakWrites,n); return }
        if(tag=="RX") {
            if(n !in 0L until messageTypes.size.toLong()) return
            if(firstMessage==null) firstMessage=ms
            messages++
            if(messageTypes[n.toInt()]=="commands") commandBatches++
            lastMessage="${messageTypes[n.toInt()]} at ${ms}ms"
            return
        }
        if(tag=="FRAME_INVALID") {
            if(n in 1L until frameReasons.size.toLong()) details.add(frameReasons[n.toInt()])
            return
        }
        if(tag=="FRAME_TICK") {
            if(++collisions==1) details.add("first ID collision prevented at ${ms}ms")
            return
        }
        if(tag=="FRAME_OK") { accepted=ms; return }
        if(tag.startsWith("FIELD_") || tag.startsWith("ISSUE_")) {
            val k=tag.substringAfter('_').lowercase()
            if(tag.startsWith("FIELD_") && k in fields) details.add("mentions $k")
            if(tag.startsWith("ISSUE_") && k in issues) details.add("term $k")
            return
        }
        if(tag=="FAULT") {
            if(n in 0L until failures.size.toLong()) details.add(failures[n.toInt()])
            return
        }
        val label=when(tag) {
            "NOTE_SENT" -> { noteStatus="sent · receipt pending"; return }
            "NOTE_ACCEPTED" -> { noteStatus="input receipt matched"; return }
            "ANSWER" -> "signaling answer"
            "WITH_BUTTON" -> "log + button"
            "LOG_ONLY" -> "log only"
            "CREATED" -> {calls++; "creation received"}
            "CONNECTED" -> "activated"
            "DUPLICATE" -> "repeat creation"
            "ID_MISMATCH" -> "creation ID mismatch"
            "STOP_COMMAND" -> { stopCommands++; "computer.stop received" }
            "DROP" -> "link lost"
            "RECOVER" -> "link recovered"
            "INPUT" -> "touch interrupted input"
            "TARGET" -> "input target changed"
            "LINK_INPUT" -> "link interrupted input"
            "CHECK" -> {checkAt=ms;checks++;"check started"}
            "ALLOWED","SAFETY_BLOCKED","SAFETY_CANCELLED","SAFETY_UNAVAILABLE","SAFETY_INVALID",
            "SAFETY_MISSING","SAFETY_MISMATCH","SAFETY_OVERLAP" -> {
                val duration=checkAt?.let { " · ${ms-it}ms" }.orEmpty()
                checkAt=null
                "check "+tag.removePrefix("SAFETY_").lowercase()+duration
            }
            "PAGED_OFFER" -> {state="paged offer r$value"; state}
            "CONTROL_OFFER" -> {state="sample control r$value"; "same sample item · none deferred"}
            "PAGE_HEAD" -> { head=value ?: 0; return }
            "PAGE_DEFER" -> { deferred=value ?: 0; return }
            "PAGE_COUNT" -> { pages=value ?: 0; return }
            "STREAM_GZIP" -> { stream="gzip-binary-v1"; "binary stream requested" }
            "STREAM_TEXT" -> { stream="JSON"; "individual page requested" }
            "STREAM_OTHER" -> {
                stream=listOf("unknown string","object","array","other").getOrNull(n.toInt()) ?: "other"
                "unsupported stream · $stream"
            }
            "BINARY_PARTS" -> { if(n in 1..9) binaryParts+=n; return }
            "BINARY_DRAIN" -> { drained=true; "local send buffer empty" }
            "BINARY_TIMEOUT" -> "no drain signal before timeout"
            "BINARY_UPDATE" -> "memory update during read-only test · ignored"
            "BINARY_START" -> { requests=pages.toInt(); "binary archive queued" }
            "PAGE_QUEUED" -> { requests++; "page $value queued" }
            "PAGE_DISPATCH" -> { sent++; "page $value sent to transport" }
            "PAGE_BUSY" -> "page send queue unavailable"
            "PAGE_OFFER" -> {state="sample r$value"; "sample history · 1 recent + 2 deferred"}
            "PAGE_WAIT" -> "waiting for page request"
            "PAGE_SENT" -> "sample page 0 queued · $value chunks"
            "PAGE_NONE" -> "no page requested"
            "PAGE_STREAM" -> "unsupported page stream"
            "PAGE_ORIGIN" -> "page origin mismatch"
            "PAGE_INDEX" -> "unexpected page index or repeat limit"
            "PAGE_DONE" -> "page test ended"
            "TEST_OFFER" -> {state="test r$value"; "test snapshot · deferred_tasks omitted"}
            "TEST_MATCH" -> {state="test matched r$value"; "test history + revision matched"}
            "TEST_UNCONFIRMED" -> {state="test unconfirmed"; "creation without matching memory metadata"}
            "CHECKPOINT_OFFER" -> {state="checkpoint offered r$value"; state}
            "CHECKPOINT_MATCH" -> {state="checkpoint matched r$value"; state}
            "DESCRIPTOR_MISMATCH" -> {
                val fields=listOf("resume","retention_days","remaining_items","last_item_sequence")
                if (n !in 0L until fields.size.toLong()) return
                "history descriptor mismatch · "+fields[n.toInt()]
            }
            "OFFER" -> {state="offered r$value"; state}
            "HISTORY" -> "history field present"
            "NO_HISTORY" -> "history missing"
            "WRONG_HISTORY" -> "history mismatch"
            "NO_REVISION" -> "revision missing"
            "WRONG_REVISION" -> "revision mismatch"
            "WINDOW","WINDOW_CHANGED" -> {lastWindow=value; "window $value"}
            "REVISION" -> {lastRevision=value; "revision $value"}
            "ACCEPTED","RESTORED" -> {state="matched r$value"; "history + revision matched"}
            "SAVED" -> {saves++;lastRevision=value; "saved r$value"}
            "UNREQUESTED" -> "unsolicited update"
            "CHUNK" -> "chunked update"
            "ARCHIVE" -> "archive transfer requested"
            "TELEMETRY" -> "frame metrics seen"
            "TOTALS" -> "token fields seen"
            "MARK" -> {
                val age=lastFrame?.let { "${ms-it}ms" } ?: "unknown"
                val mark="${ms}ms · Lost context · command batches $commandBatches · computer.stop $stopCommands · checks $checks · frame age $age · window ${lastWindow ?: "?"} · revision ${lastRevision ?: "?"}"
                if(markers.size==5) markers.removeFirst()
                markers.addLast(mark)
                "Lost context"
            }
            else -> return
        }
        if(!detailed && tag !in setOf("CHECKPOINT_OFFER","CHECKPOINT_MATCH","DESCRIPTOR_MISMATCH","OFFER","ACCEPTED","RESTORED","SAVED","ARCHIVE","ANSWER","CREATED","NO_HISTORY","NO_REVISION","WRONG_HISTORY","WRONG_REVISION")) return
        if(recent.size==32) recent.removeFirst()
        recent.addLast("${ms}ms · $label")
    }
    fun summary(): String = if(!detailed && !memory) "" else buildString {
        append("Memory $state · $saves save receipts")
        if(detailed) {
            append("\nCreations $calls · command batches $commandBatches · computer.stop $stopCommands · checks $checks")
            append("\nLast window ${lastWindow ?: "unknown"} · revision ${lastRevision ?: "unknown"}")
        }
        latestUsage?.let { last ->
            val initial=initialUsage ?: last
            append("\nLocal state "+((initial.bytes+1023)/1024)+" → "+((last.bytes+1023)/1024)+
                " KiB / ${last.budget/1024} KiB · items "+initial.items+" → "+last.items+" / ${last.maxItems}")
            last.warning?.let { append(" · $it at least 90% full") }
            if(saves>0) append(" · slowest save "+slowestSave+"ms")
            if(peakWrites>0) append(" · peak pending $peakWrites")
            if (last.startup>0) append("\nStartup data ${(last.startup+1023)/1024} / ${StorageBudget.STARTUP/1024} KiB · tasks ${last.tasks} · files ${last.files}")
        }
        if(noteStatus.isNotEmpty()) append("\nNew call note · $noteStatus")
        if(pages>0) append("\nPaging · $head recent · $deferred deferred · $pages pages · $requests queued · $sent sent to transport")
        if(stream.isNotEmpty()) {
            append("\nStream · $stream")
            if(stream=="gzip-binary-v1") append(" · $binaryParts chunks · local buffer "+if(drained) "drained" else "drain unconfirmed")
        }
        if(messages>0) append("\nMessages $messages · first ${firstMessage}ms · last $lastMessage")
        if(detailed) {
            append("\nFirst eligible frame ").append(firstFrame?.let{"${it}ms"} ?: "unseen")
            append(" · JS processed ").append(accepted?.let{"${it}ms"} ?: "unseen")
        }
        if(detailed && (eligible>0 || collisions>0))
            append("\nEligible frames $eligible · ID collisions prevented $collisions")
        if(details.isNotEmpty()) append("\nDiagnostic · ").append(details.joinToString(" · "))
        (markers+recent).forEach {append("\n").append(it)}
        endedAt?.let { append("\n${it}ms · ended") }
    }
}
