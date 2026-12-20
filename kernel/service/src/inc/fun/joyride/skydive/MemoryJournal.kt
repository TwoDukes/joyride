package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject

internal data class MemoryUsage(val bytes:Int, val items:Int)

// Rows remain immutable. A failed write discards this edit without mutating the
// committed index. The header already accounts for the array brackets.
internal class MemoryTable(rows:List<JSONObject>, id:(JSONObject)->Any) {
    private val data=linkedMapOf<Any,JSONObject>()
    private var bytes=0
    private fun length(row:JSONObject?)=row?.toString()?.toByteArray()?.size ?: 0
    init {
        for (row in rows) {
            require(data.put(id(row),row)==null)
            bytes+=length(row)
        }
    }
    val size get()=data.size
    fun edit()=Edit()
    inner class Edit {
        private val changed=linkedMapOf<Any,JSONObject?>()
        private var rowBytes=bytes
        var size=data.size
            private set
        val payloadBytes get()=rowBytes + (size-1).coerceAtLeast(0)
        operator fun get(id:Any)=if(id in changed) changed[id] else data[id]
        fun containsKey(id:Any)=get(id)!=null
        fun put(id:Any, row:JSONObject?) {
            require(id !in changed)
            val old=data[id]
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
        fun array()=JSONArray().also { out -> values().forEach { out.put(it) } }
        fun applyChanges() {
            for((id,row) in changed) if(row==null) data.remove(id) else data[id]=row
            bytes=rowBytes
        }
    }
}

// The whole bounded tail is replaced atomically on each small edit. A full
// checkpoint supersedes it every 128 writes, at 96 KiB, and before each offer.
internal class MemoryJournal(private val write:(JSONObject,MemoryUsage,Int,Int)->Unit) {
    companion object {
        const val LIMIT=127
        const val BYTES=96*1024
    }
    private val entries=mutableListOf<JSONObject>()
    private var used=0
    fun reset() { entries.clear(); used=0 }
    fun append(head:JSONObject, change:JSONObject, now:Long, usage:MemoryUsage,
               tasks:Int, files:Int):Boolean {
        if(entries.size>=LIMIT) return false
        val entry=JSONObject().put("at",now).put("change",change)
        val length=entry.toString().toByteArray().size + 1
        if(used+length+128>BYTES) return false
        val tail=JSONObject().put("number",head.getLong("number"))
            .put("base",change.getLong("base_revision")-entries.size)
            .put("edits",JSONArray(entries).put(entry))
        write(tail,usage,tasks,files)
        entries.add(entry)
        used+=length
        return true
    }
}
