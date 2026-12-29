package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

// Only these local categories and bounded counts may enter session diagnostics.
internal enum class MemoryIssue(val label:String) {
    UPDATE("unexpected update field"), NEXT("next_task_id missing or invalid"),
    TASK_ROW("task list or ID"), TASK_ID("task ID outside allocation"),
    TASK_TEXT("task title or request"), SOURCE("task source"), STATE("task state"),
    FILE_ROW("file list or ID"), FILE_VER("file revision missing or invalid"),
    ITEM_ROW("item list or ID"), ITEM_VER("item revision missing or invalid"),
    ZERO_FILE("zero file revision"), ZERO_ITEM("zero item revision"),
    STALE("record revision did not advance"), CIPHER("file ciphertext missing or invalid"),
    ATTACHMENT("item attachments unsupported or malformed"), KIND("unknown item kind"),
    OPAQUE("opaque record needs ciphertext only"), SHAPE("unexpected opaque record field"),
    EXPIRY("item expiry missing or invalid"), EXPIRED("item already expired"),
    OWNER("file owner task missing or invalid"), TASK_REF("file task references"),
    ITEM_REF("file item references"), ROW_LIMIT("history item limit"),
    TASK_LIMIT("task count limit"), FILE_LIMIT("file count limit"),
    STARTUP_LIMIT("startup data exceeds 5,888 KiB including task and file data"),
    SIZE("snapshot exceeds storage budget"), FORMAT("snapshot encoding"),
    WRITER("memory writer inactive"), SEAL("local encryption failed"),
    WRITE("local file write failed"), VERIFY("local read-back failed"), INDEX("local metadata failed");

    val storage get() = this in setOf(WRITER, SEAL, WRITE, VERIFY, INDEX)
}

internal class VaultFailure(val issue:MemoryIssue):Exception()

internal data class MemoryFailure(val issue:MemoryIssue, val tasks:Int, val files:Int, val items:Int) {
    fun describe() = issue.label + " · upserts " + listOf(tasks,files,items).joinToString("/") {
        when { it < 0 -> "?"; it > 2048 -> "2048+"; else -> it.toString() }
    } + " tasks/files/items"
}

// Version 1 state with explicit, single-use checkpoint offers. No media transfer, remote file access, or command replay.
internal class MemoryState(initial: JSONObject, private val journal: MemoryJournal? = null,
                           private val files: PageFiles? = null,
                           private val persist: (JSONObject) -> Unit) {
    companion object {
        const val AUTO_PAGE_BYTES = 6 * 1024 * 1024
        const val MAX = 16 * 1024 * 1024
        const val RESUME_MS = 8 * 60 * 60 * 1000L
        const val MAX_ITEMS = 65536
        const val MAX_UPDATE = 512 * 1024
        fun unpack(disk:JSONObject): JSONObject {
            if(!disk.has("format")) return disk
            require(disk.getInt("format")==2)
            return disk.getJSONObject("record").also { it.put("local_pages",disk.getJSONArray("pages")) }
        }
        fun empty() = JSONObject().put("number",0).put("snapshot",JSONObject()
            .put("version",1).put("revision",0).put("next_task_id",1)
            .put("tasks",JSONArray()).put("files",JSONArray()).put("items",JSONArray())
            .put("deferred_files",JSONArray()))
        private fun positive(raw: Any?, zero: Boolean = false): Long {
            require(raw is Int || raw is Long)
            return (raw as Number).toLong().also { require(it in (if(zero) 0L else 1L)..9007199254740991L) }
        }
        private fun key(raw: Any?) = (raw as? String)?.takeIf {
            it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl)
        } ?: throw IllegalArgumentException()
        private fun list(obj: JSONObject, name: String, limit:Int=2048): List<Any> {
            if (!obj.has(name)) return emptyList()
            val arr = obj.getJSONArray(name)
            require(arr.length() <= limit)
            return List(arr.length()) { arr.get(it) }
        }
        private val normalKinds=setOf("user_text","assistant_text","command","command_result")
        private val opaqueKinds=setOf("system_prompt","reasoning","observation","image_header")
        private val opaqueKeys=setOf("id","kind","task_ids","created","expires_at","revision","ciphertext","text","attachments")
        private val edits = setOf("base_revision","update_id","origin_event_id","next_task_id",
            "upsert_tasks","delete_task_ids","upsert_files","delete_file_ids","upsert_items","delete_item_ids")
        private fun digest(bytes: ByteArray) =
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    @Volatile var failure:MemoryFailure? = null
        private set
    private var step=MemoryIssue.UPDATE
    // Only the small header is serialized for each incoming edit. Tables are indexed
    // once and staged separately until the corresponding encrypted write succeeds.
    private val budget=files?.budget ?: MAX
    private val itemLimit=if(files!=null) StorageBudget.ROWS else MAX_ITEMS
    private fun usageOf(size:Int, index:Map<String,MemoryTable>): MemoryUsage {
        val items=index.getValue("items")
        return MemoryUsage(size,items.size,budget,itemLimit,index.getValue("tasks").size,
            index.getValue("files").size,size-items.edit().payloadBytes)
    }
    private var root=header(initial)
    private var tables=index(initial.getJSONObject("snapshot"),if(initial.has("local_pages"))
        HistoryShelf.open(initial.getJSONArray("local_pages"),requireNotNull(files)) else HistoryShelf.EMPTY)
    private fun header(record:JSONObject):JSONObject {
        val s=record.getJSONObject("snapshot")
        val metadata=JSONObject()
        s.keys().forEach { key ->
            metadata.put(key,if(key in setOf("tasks","files","items")) JSONArray() else s.get(key))
        }
        return JSONObject().put("number",record.getLong("number")).put("snapshot",metadata)
            .also { h ->
                for (field in listOf("digest","historyId","activity"))
                    if(record.has(field)) h.put(field,record.get(field))
            }
    }
    private fun index(s:JSONObject, shelf:HistoryShelf=HistoryShelf.EMPTY)=listOf("tasks","files","items").associateWith { name ->
        val limit=if(name=="items") MAX_ITEMS else StorageBudget.RECORDS
        val rows=list(s,name,limit).map { it as JSONObject }
        if(name=="items" && shelf.count>0) require(rows.isEmpty())
        MemoryTable(rows,if(name=="items") shelf else HistoryShelf.EMPTY) { row ->
            if(name=="tasks") positive(row.get("id")) else key(row.get("id"))
        }
    }
    private fun full(head:JSONObject, edits:Map<String,MemoryTable.Edit> = emptyMap(),
                     withoutItems:Boolean=false):JSONObject {
        val record=JSONObject(head.toString())
        val s=record.getJSONObject("snapshot")
        for((name,table) in tables) if(!withoutItems || name!="items")
            s.put(name,(edits[name] ?: table.edit()).array())
        return record
    }
    private fun byteSize(head:JSONObject, index:Map<String,MemoryTable>) =
        head.toString().toByteArray().size + index.values.sumOf { it.edit().payloadBytes }
    var usage=usageOf(byteSize(root,tables),tables)
        private set
    private val snapshot get() = root.getJSONObject("snapshot")
    val revision get() = snapshot.getLong("revision")
    private val bytes = ByteArrayOutputStream()
    private var part = 0
    private var count = 0
    private var transfer = ""
    val incomplete get() = part != 0

    // Only a committed edit after session.created makes the encrypted history reusable.
    // A new offer consumes that eligibility. No silent fallback or automatic retry.
    fun begin(nowMs:Long = System.currentTimeMillis(), resume:Boolean = false,
              preview:Boolean=false, autoPage:Boolean=false, bind:((HistoryArchive)->Unit)?=null): JSONObject {
        require(!resume || bind==null)
        require(!preview || bind!=null)
        require(!autoPage || (bind!=null && !preview))
        val s = snapshot
        require(s.getInt("version")==1 && revision>=0)
        val previous=positive(root.get("number"),true)
        val number=positive(if(resume) previous else previous+1)
        val historyId=if(resume) {
            val at=positive(root.opt("activity"))
            require(nowMs>=at && nowMs-at<RESUME_MS && revision>0 && !s.has("deferred_tasks"))
            key(root.get("historyId")).also { require(UUID.fromString(it).toString()==it) }
        } else UUID.randomUUID().toString()
        val useShelf=files!=null && (tables.getValue("items").onDisk || usage.bytes>=AUTO_PAGE_BYTES ||
            usage.items>MAX_ITEMS)
        val wrapper=full(root,withoutItems=useShelf).put("number",number).put("historyId",historyId)
        wrapper.remove("activity")
        // Build 31 persisted an empty placeholder before even a failed handshake.
        // Only remove that exact shape. Non-empty or unfamiliar deferred work
        // needs archive support, so never silently drop it or rewrite that record.
        if (s.has("deferred_tasks")) {
            val old=s.getJSONObject("deferred_tasks")
            require(old.length()==4 && old.getJSONArray("ids").length()==0 &&
                old.getJSONArray("submission_ids").length()==0 &&
                positive(old.get("visible_count"),true)==0L && positive(old.get("wire_bytes"),true)==0L)
            wrapper.getJSONObject("snapshot").remove("deferred_tasks")
        }
        val loaded=wrapper.getJSONObject("snapshot")
        if(useShelf) return beginShelf(wrapper,nowMs,resume,preview,autoPage,bind)
        val records=list(loaded,"items",MAX_ITEMS).map { it as JSONObject }
        val live=records.filter { unexpired(it,nowMs) }
        if(live.size!=records.size) {
            require(!resume) // A pruned snapshot no longer equals the remote checkpoint.
            val ids=live.map { key(it.get("id")) }.toSet()
            // Do not silently alter an opaque file which depends on expired history.
            require(list(loaded,"files",StorageBudget.RECORDS).all { file ->
                list(file as JSONObject,"referenced_item_ids").all { key(it) in ids }
            })
            wrapper.getJSONObject("snapshot").put("items",JSONArray(live))
        }
        val updated=if(live.size==records.size) tables else index(loaded)
        val nextHeader=header(wrapper)
        val size=byteSize(nextHeader,updated)
        require(size<=MAX)
        // Decide after expiry. Only history items can be paged, never files or tasks.
        val large = size >= AUTO_PAGE_BYTES && updated.getValue("items").edit().payloadBytes + 2 > HistoryArchive.PAGE
        val history=JSONObject().put("id",historyId).put("number",number)
            .put("resume",resume).put("retention_days",14).put("remaining_items",0)
        val offer=JSONObject().put("history",history)
        if(resume) {
            val checkpoint=JSONObject().put("revision",positive(loaded.get("revision")))
                .put("last_update_id",key(loaded.get("last_update_id")))
            offer.put("state_checkpoint",checkpoint)
        } else if(bind!=null && (!autoPage || large)) {
            // Do not trim the live tables. Build a separate wire view of eligible
            // records and keep the remainder frozen across later edits.
            val archive=HistoryArchive(revision,live,HistoryArchive.PAGE)
            if(archive.remaining<=0 || archive.head.length()==0) throw PageFailure(PageIssue.COUNT)
            val visible=(0 until archive.head.length()).map { archive.head.getJSONObject(it).getString("id") }.toSet()
            if(list(loaded,"files",StorageBudget.RECORDS).any { f ->
                list(f as JSONObject,"referenced_item_ids").any { key(it) !in visible }
            }) throw PageFailure(PageIssue.FILE)
            val subset=JSONObject()
            loaded.keys().forEach { name -> subset.put(name,if(name=="items") archive.head else loaded.get(name)) }
            if(subset.toString().toByteArray().size>AUTO_PAGE_BYTES) throw PageFailure(PageIssue.SIZE)
            history.put("remaining_items",archive.remaining)
            offer.put("state_snapshot",subset)
            bind(archive)
            if(preview) return offer
        } else offer.put("state_snapshot",loaded)
        persist(wrapper)
        journal?.reset()
        root=nextHeader
        tables=updated
        usage=usageOf(size,updated)
        return offer
    }

    private fun unexpired(item:JSONObject, nowMs:Long)=HistoryShelf.expiryMs(item)>nowMs

    // The disk-only index never enters the signaling message. A fresh history
    // references frozen blocks, so edits made during upload cannot change them.
    private fun beginShelf(wrapper:JSONObject,now:Long,resume:Boolean,preview:Boolean,
                           autoPage:Boolean,bind:((HistoryArchive)->Unit)?):JSONObject {
        val store=requireNotNull(files)
        val base=wrapper.getJSONObject("snapshot")
        val edit=tables.getValue("items").edit()
        val shelf=edit.pack(store,now,preview)
        if(resume) require(shelf.count==edit.size)
        val updated=index(base,shelf)
        val next=header(wrapper)
        val size=byteSize(next,updated)
        if (!resume && size>budget) throw PageFailure(PageIssue.CAPACITY)
        require(size<=budget && shelf.count<=itemLimit)
        val history=JSONObject().put("id",wrapper.getString("historyId")).put("number",wrapper.getLong("number"))
            .put("resume",resume).put("retention_days",14).put("remaining_items",0)
        val offer=JSONObject().put("history",history)
        val paged=bind!=null && (!autoPage || size>=AUTO_PAGE_BYTES && shelf.pageCount>1)
        val visible=when {
            resume -> null
            paged -> {
                if(shelf.pageCount<2) throw PageFailure(PageIssue.COUNT)
                val archive=HistoryArchive(revision,emptyList(),HistoryArchive.PAGE,shelf)
                history.put("remaining_items",archive.remaining)
                archive
            }
            else -> null
        }
        if(resume) {
            offer.put("state_checkpoint",JSONObject().put("revision",positive(base.get("revision")))
                .put("last_update_id",key(base.get("last_update_id"))))
        } else {
            val rows=visible?.head ?: shelf.inline()
            if(base.getJSONArray("files").length()!=0) {
                val ids=(0 until rows.length()).map { rows.getJSONObject(it).getString("id") }.toSet()
                if(list(base,"files",StorageBudget.RECORDS).any { f ->
                    list(f as JSONObject,"referenced_item_ids").any { key(it) !in ids }
                }) throw PageFailure(PageIssue.FILE)
            }
            val wire=JSONObject()
            base.keys().forEach { name -> wire.put(name,if(name=="items") rows else base.get(name)) }
            if(wire.toString().toByteArray().size>AUTO_PAGE_BYTES) throw PageFailure(PageIssue.SIZE)
            offer.put("state_snapshot",wire)
        }
        if(visible!=null) {
            store.pin(shelf)
            requireNotNull(bind)(visible)
        }
        if(preview) return offer
        saveShelf(wrapper,shelf,usageOf(size,updated))
        root=next
        tables=updated
        return offer
    }

    private fun saveShelf(wrapper:JSONObject,shelf:HistoryShelf,counts:MemoryUsage) {
        val s=wrapper.getJSONObject("snapshot")
        check(s.getJSONArray("items").length()==0)
        // Versioned outer envelope keeps old readers from interpreting sparse state as complete.
        persist(JSONObject().put("format",2).put("record",wrapper).put("pages",shelf.metadata())
            .put("bytes",counts.bytes).put("items",counts.items))
        journal?.reset()
        usage=counts
        runCatching { files?.collect(shelf) }
    }

    private fun body(event: JSONObject): JSONObject? {
        require(event.has("update") xor event.has("chunk"))
        if (event.has("update")) {
            require(!incomplete)
            return event.getJSONObject("update")
        }
        val piece = event.getJSONObject("chunk")
        val id = key(piece.get("update_id"))
        val n = positive(piece.get("count"))
        require(n<=128 && positive(piece.get("index"),true)==part.toLong())
        if (part==0) { count=n.toInt(); transfer=id }
        require(transfer==id && n.toInt()==count)
        val more=Base64.getDecoder().decode(piece.getString("data"))
        require(more.isNotEmpty() && bytes.size()+more.size<=MAX_UPDATE)
        bytes.write(more)
        if (++part<count) return null
        val raw=bytes.toByteArray().decodeToString(throwOnInvalidSequence=true)
        bytes.reset()
        part=0
        return JSONObject(raw).also { require(it.get("update_id")==id) }
    }

    // No successful receipt leaves the worker until the atomic write has completed.
    fun process(event: JSONObject): JSONObject {
        failure=null
        val update=body(event) ?: return JSONObject().put("partial",true)
        return commit(update,System.currentTimeMillis(),false)
    }

    // Replay local data mutations only. No commands, JS callbacks or network receipts.
    fun recoverPages(pages:List<JSONObject?>) {
        require(pages.size<=MemoryJournal.PAGES)
        var gap=false
        var replaying=false
        for ((slot,tail) in pages.withIndex()) {
            if(tail==null) { gap=true; continue }
            require(!gap && (slot==0 && !tail.has("page") || positive(tail.get("page"),true)==slot.toLong()))
            val before=revision
            recover(tail)
            // A durable checkpoint can supersede a whole prefix after a crash.
            // Never accept overlapping or duplicate pages inside a live tail.
            if(revision==before) require(!replaying)
            else { require(slot==0 || replaying); replaying=true }
        }
    }

    fun recover(tail:JSONObject) {
        val entries=tail.getJSONArray("edits")
        require(entries.length() in 1..MemoryJournal.LIMIT)
        val base=positive(tail.get("base"),true)
        val number=positive(tail.get("number"),true)
        // A process may exit after a checkpoint is durable but before tail cleanup.
        if(base+entries.length()<=revision && number<=root.getLong("number")) return
        require(number==root.getLong("number") && base==revision)
        for (i in 0 until entries.length()) {
            val row=entries.getJSONObject(i)
            val result=commit(row.getJSONObject("change"),positive(row.get("at"),true),true)
            require(result.getString("outcome")=="committed" && revision==base+i+1)
        }
    }

    private fun commit(update:JSONObject, now:Long, recovering:Boolean):JSONObject {
        val id=key(update.get("update_id"))
        val hash=digest(update.toString().toByteArray())
        val receipt=JSONObject().put("update_id",id).put("revision",revision)
        fun reject(why:String)=receipt.put("outcome","rejected").put("reason",why)
        if(id==snapshot.optString("last_update_id"))
            return if(hash==root.optString("digest")) receipt.put("outcome","committed") else reject("revision_conflict")
        if (positive(update.get("base_revision"),true)!=revision) return reject("revision_conflict")
        // Local diagnostics never change the protocol receipt or include payload values.
        fun countRows(field:String) = if (!update.has(field)) 0 else update.optJSONArray(field)?.length() ?: -1
        try {
            val (result,changes)=merge(update,now,recovering)
            step=MemoryIssue.FORMAT
            val candidate=JSONObject().put("snapshot",result).put("digest",hash).put("number",root.getLong("number"))
            // Replaying the authenticated tail uses the original edit time. A duplicate,
            // partial or failed write cannot create a binding or extend its lifetime.
            if(root.has("historyId")) candidate.put("historyId",root.getString("historyId")).put("activity",now)
            val size=candidate.toString().toByteArray().size + changes.values.sumOf { it.payloadBytes }
            step=MemoryIssue.SIZE
            require(size in 1..(if(recovering && files!=null) StorageBudget.bytes(StorageBudget.DEFAULT) else budget))
            val items=changes.getValue("items")
            val nextUsage=MemoryUsage(size,items.size,budget,itemLimit,changes.getValue("tasks").size,
                changes.getValue("files").size,size-items.payloadBytes)
            step=MemoryIssue.STARTUP_LIMIT
            if(files!=null) require(nextUsage.startup<=StorageBudget.STARTUP)
            step=MemoryIssue.WRITE
            if (!recovering && journal?.append(candidate,update,now,nextUsage,
                    changes.getValue("tasks").size,changes.getValue("files").size)!=true) {
                if(files!=null && (size>=AUTO_PAGE_BYTES || tables.getValue("items").onDisk || nextUsage.items>MAX_ITEMS)) {
                    val shelf=changes.getValue("items").pack(files)
                    val wrapper=full(candidate,changes,withoutItems=true)
                    val updated=index(wrapper.getJSONObject("snapshot"),shelf)
                    check(byteSize(candidate,updated)==size)
                    saveShelf(wrapper,shelf,nextUsage)
                    tables=updated
                    root=candidate
                    return receipt.put("revision",revision).put("outcome","committed")
                }
                persist(full(candidate,changes))
                journal?.reset()
            }
            changes.values.forEach { it.applyChanges() }
            root=candidate
            usage=nextUsage
        } catch (e:Exception) {
            failure=MemoryFailure((e as? VaultFailure)?.issue ?: step,
                countRows("upsert_tasks"),countRows("upsert_files"),countRows("upsert_items"))
            return reject("storage_failure")
        }
        return receipt.put("revision",revision).put("outcome","committed")
    }

    private fun merge(update: JSONObject, now:Long, recovering:Boolean):Pair<JSONObject,Map<String,MemoryTable.Edit>> {
        step=MemoryIssue.UPDATE
        require(update.keys().asSequence().all { it in edits })
        step=MemoryIssue.NEXT
        val next=positive(update.get("next_task_id"))
        require(next>=snapshot.getLong("next_task_id") && revision<9007199254740991L)
        fun rows(name:String, singular:String, id:(Any)->Any):MemoryTable.Edit {
            val rowStep=when(name) {
                "tasks" -> MemoryIssue.TASK_ROW
                "files" -> MemoryIssue.FILE_ROW
                else -> MemoryIssue.ITEM_ROW
            }
            step=rowStep
            val table=tables.getValue(name).edit()
            val touched=mutableSetOf<Any>()
            for (v in list(update,"delete_"+singular+"_ids")) {
                val k=id(v); require(touched.add(k));table.put(k,null)
            }
            for (v in list(update,"upsert_"+name)) {
                step=rowStep
                val row=v as JSONObject
                val k=id(row.get("id"))
                require(touched.add(k))
                if (name=="tasks") {
                    step=MemoryIssue.TASK_ID
                    require((k as Long)<next && (table.containsKey(k) || k>=snapshot.getLong("next_task_id")))
                    step=MemoryIssue.TASK_TEXT
                    require(row.get("title") is String && row.get("request") is String)
                    step=MemoryIssue.SOURCE
                    require(row.get("source") in listOf("typed","spoken_summary"))
                    step=MemoryIssue.STATE
                    require(row.get("state") in listOf("active","queued","done"))
                } else {
                    val file=name=="files"
                    step=if(file) MemoryIssue.FILE_VER else MemoryIssue.ITEM_VER
                    val ver=positive(row.get("revision"),true)
                    step=if(file) MemoryIssue.ZERO_FILE else MemoryIssue.ZERO_ITEM
                    require(ver>0)
                    step=MemoryIssue.STALE
                    require(ver>(table[k]?.getLong("revision") ?: 0))
                    if (file) {
                        step=MemoryIssue.CIPHER
                        require((row.get("ciphertext") as String).isNotEmpty())
                    } else {
                        step=MemoryIssue.ATTACHMENT
                        require(row.isNull("attachments") || list(row,"attachments").isEmpty())
                        step=MemoryIssue.KIND
                        val kind=row.get("kind") as String
                        if (kind !in normalKinds) {
                            require(kind in opaqueKinds)
                            // Preserve sealed history only as opaque state. Never decode or render it.
                            step=MemoryIssue.OPAQUE
                            require(row.isNull("text") && !((row.opt("ciphertext") as? String).isNullOrBlank()))
                            step=MemoryIssue.SHAPE
                            require(row.keys().asSequence().all { it in opaqueKeys })
                            if(row.has("task_ids")) list(row,"task_ids").forEach { positive(it) }
                            if(row.has("created")) require(row.get("created") is Number)
                        }
                        step=MemoryIssue.EXPIRY
                        if(files!=null) {
                            step=MemoryIssue.SIZE
                            require(row.toString().toByteArray().size+2<=HistoryArchive.PAGE)
                            step=MemoryIssue.ITEM_ROW
                            if(!recovering && usage.bytes>=AUTO_PAGE_BYTES) HistoryShelf.checkRow(row)
                            step=MemoryIssue.EXPIRY
                        }
                        val live=unexpired(row,now)
                        step=MemoryIssue.EXPIRED
                        require(live)
                    }
                }
                table.put(k,row)
            }
            step=when(name) {
                "tasks" -> MemoryIssue.TASK_LIMIT
                "files" -> MemoryIssue.FILE_LIMIT
                else -> MemoryIssue.ROW_LIMIT
            }
            require(table.size <= (if(name=="items") itemLimit else StorageBudget.RECORDS))
            return table
        }
        val tasks=rows("tasks","task"){positive(it)}
        val files=rows("files","file"){key(it)}
        val items=rows("items","item"){key(it)}
        for (f in files.values()) {
            step=MemoryIssue.OWNER
            if(!f.isNull("owner_task_id")) require(tasks.containsKey(positive(f.get("owner_task_id"))))
            step=MemoryIssue.TASK_REF
            require(list(f,"referenced_task_ids").all {tasks.containsKey(positive(it))})
            step=MemoryIssue.ITEM_REF
            require(list(f,"referenced_item_ids").all {items.containsKey(key(it))})
        }
        step=MemoryIssue.FORMAT
        return JSONObject(snapshot.toString()).put("revision",revision+1)
            .put("last_update_id",key(update.get("update_id"))).put("next_task_id",next)
            .let { it to mapOf("tasks" to tasks,"files" to files,"items" to items) }
    }
}
