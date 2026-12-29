package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject

internal data class MemoryUsage(val bytes:Int, val items:Int,
                               val budget:Int=MemoryState.MAX, val maxItems:Int=MemoryState.MAX_ITEMS,
                               val tasks:Int=0, val files:Int=0, val startup:Int=0) {
    val warning: String? get() = when {
        startup.toLong()*10 >= StorageBudget.STARTUP.toLong()*9 -> "Startup data"
        tasks.toLong()*10 >= StorageBudget.RECORDS.toLong()*9 -> "Task count"
        files.toLong()*10 >= StorageBudget.RECORDS.toLong()*9 -> "File count"
        items.toLong()*10 >= maxItems.toLong()*9 -> "History item count"
        bytes.toLong()*10 >= budget.toLong()*9 -> "Storage"
        else -> null
    }
    val nearLimit get() = warning != null
}

// Rows remain immutable. A failed write discards this edit without mutating the
// committed index. The header already accounts for the array brackets.
internal class MemoryTable(rows:List<JSONObject>, private val shelf:HistoryShelf=HistoryShelf.EMPTY, id:(JSONObject)->Any) {
    private val data=linkedMapOf<Any,JSONObject>()
    private var bytes=shelf.rowBytes
    private val retired=mutableSetOf<String>()
    private fun length(row:JSONObject?)=row?.toString()?.toByteArray()?.size ?: 0
    init {
        for (row in rows) {
            require(data.put(id(row),row)==null)
            bytes+=length(row)
        }
    }
    val size get()=data.size+shelf.count-retired.size
    val onDisk get()=shelf.count>0
    fun edit()=Edit()
    inner class Edit {
        private val changed=linkedMapOf<Any,JSONObject?>()
        private var rowBytes=bytes
        var size=this@MemoryTable.size
            private set
        val payloadBytes get()=rowBytes + (size-1).coerceAtLeast(0)
        private val retiring=mutableSetOf<String>()
        private fun existing(id:Any): JSONObject? = data[id] ?:
            if(id is String && id !in retired) shelf.lookup(id) else null
        operator fun get(id:Any)=if(id in changed) changed[id] else existing(id)
        fun containsKey(id:Any)=get(id)!=null
        fun put(id:Any, row:JSONObject?) {
            require(id !in changed)
            val old=existing(id)
            if(old!=null && id !in data) retiring.add(id as String)
            rowBytes+=length(row)-length(old)
            if(old==null && row!=null) size++
            if(old!=null && row==null) size--
            changed[id]=row
        }
        fun values():Sequence<JSONObject> = sequence {
            for((id,row) in data) {
                if(id !in changed) yield(row) else changed[id]?.let { yield(it) }
            }
            for((id,row) in changed) if(row!=null && id !in data) yield(row)
        }
        fun array():JSONArray {
            check(!onDisk)
            return JSONArray().also { out -> values().forEach { out.put(it) } }
        }
        fun pack(files: PageFiles, now:Long?=null, preview:Boolean=false): HistoryShelf {
            val packed=shelf.pack(files,values(),retired+retiring,now,preview)
            if(now==null) check(packed.count==size && packed.rowBytes+(size-1).coerceAtLeast(0)==payloadBytes)
            return packed
        }
        fun applyChanges() {
            for((id,row) in changed) if(row==null) data.remove(id) else data[id]=row
            retired.addAll(retiring)
            bytes=rowBytes
        }
    }
}

// Existing single-tail records are page zero. Only the current page is
// rewritten on each edit. Completed pages remain immutable until a full
// checkpoint is durable. Old versions of the journal are readable unchanged.
internal class MemoryJournal(private val pages:Int=1,
    private val write:(JSONObject,MemoryUsage,Int,Int)->Unit) {
    companion object {
        const val LIMIT=127
        const val BYTES=96*1024
        const val PAGES=16
    }
    init { require(pages in 1..PAGES) }
    private var page=0
    private val entries=mutableListOf<JSONObject>()
    private var used=0
    fun reset() { entries.clear(); used=0; page=0 }
    fun append(head:JSONObject, change:JSONObject, now:Long, usage:MemoryUsage,
               tasks:Int, files:Int):Boolean {
        val entry=JSONObject().put("at",now).put("change",change)
        val length=entry.toString().toByteArray().size + 1
        if(length+192>BYTES) return false
        val rotate=entries.size>=LIMIT || used+length+192>BYTES
        val slot=if(rotate) page+1 else page
        if(slot>=pages) return false
        val edits=if(rotate) JSONArray() else JSONArray(entries)
        val tail=JSONObject().put("number",head.getLong("number")).put("page",slot)
            .put("base",change.getLong("base_revision")-edits.length())
            .put("edits",edits.put(entry))
        write(tail,usage,tasks,files)
        if(rotate) { entries.clear(); used=0; page=slot }
        entries.add(entry)
        used+=length
        return true
    }
}
