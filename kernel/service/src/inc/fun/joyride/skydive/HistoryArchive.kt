package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

// Only fixed labels may enter the session report.
internal enum class PageIssue(val label:String) {
    CAPACITY("Choose a larger storage limit in Native memory"),
    COUNT("Not enough eligible history to split into pages"),
    ID("Unsupported history item ID"),
    ORDER("Missing or unsupported history item creation time"),
    MEDIA("History contains an unsupported attachment"),
    ROW("A history item exceeds the page budget"),
    FILE("A task file depends on an older item"),
    SIZE("Task and file data exceed the paged startup budget")
}
internal class PageFailure(val issue:PageIssue):IllegalArgumentException()

/** Frozen item pages. A session owns a single read-only origin revision.
 * The peer never receives an unbounded archive in its JS heap. */
internal class HistoryArchive(val revision:Long, rows:List<JSONObject>, headLimit:Int, private val shelf:HistoryShelf?=null) {
    private val pages=mutableListOf<ByteArray>()
    val head=shelf?.head() ?: JSONArray()
    val remaining get()=total-head.length()
    private val total=shelf?.count ?: rows.size
    val count get()=if(shelf!=null) shelf.pageCount-1 else pages.size
    private fun page(index:Int):ByteArray {
        if(index !in 0 until count) throw IndexOutOfBoundsException()
        return shelf?.page(index+1) ?: pages[index]
    }
    init {
        require(revision in 0..9007199254740991L && headLimit in 2..PAGE)
        if(shelf!=null) {
            require(rows.isEmpty() && total in 1..StorageBudget.ROWS)
        } else buildPages(rows,headLimit)
    }
    private fun buildPages(rows:List<JSONObject>,headLimit:Int) {
        if(total !in 1..MemoryState.MAX_ITEMS) throw PageFailure(PageIssue.COUNT)
        val ids=HashSet<String>()
        for(row in rows) {
            val id=row.opt("id") as? String
            if(id==null || id.length !in 1..256 || !id.all { it.code in 33..126 } || !ids.add(id))
                throw PageFailure(PageIssue.ID)
            if((row.opt("created") as? Number)?.toDouble()?.isFinite()!=true)
                throw PageFailure(PageIssue.ORDER)
            if(!row.isNull("attachments") && row.optJSONArray("attachments")?.length()!=0)
                throw PageFailure(PageIssue.MEDIA)
        }
        val ordered=rows.sortedWith(compareByDescending<JSONObject> { it.getDouble("created") }
            .thenBy { it.getString("id") })
        val bytes=ByteArrayOutputStream()
        var used=2
        var deferred=false
        fun finish() {
            if(bytes.size()==0) return
            bytes.write(']'.code)
            pages.add(bytes.toByteArray())
            bytes.reset()
        }
        for(row in ordered) {
            val encoded=row.toString().toByteArray()
            if(encoded.size+2>PAGE) throw PageFailure(PageIssue.ROW)
            val next=used+encoded.size+if(head.length()==0) 0 else 1
            if(!deferred && next<=headLimit) {
                head.put(JSONObject(encoded.decodeToString()))
                used=next
                continue
            }
            deferred=true
            if(bytes.size()+encoded.size+2>PAGE) finish()
            bytes.write(if(bytes.size()==0) '['.code else ','.code)
            bytes.write(encoded)
        }
        finish()
    }
    fun chunks(index:Int):JSONArray {
        val page=page(index)
        val chunks=JSONArray()
        for(start in page.indices step CHUNK)
            chunks.put(Base64.getEncoder().encodeToString(page.copyOfRange(start,minOf(start+CHUNK,page.size))))
        return chunks
    }
    // Construct the envelope locally. The service supplies neither content nor
    // an address, and can only read from this call's original archive.
    fun envelopes(index:Int):List<ByteArray> {
        val parts=chunks(index)
        return List(parts.length()) { i ->
            JSONObject().put("type","memory.history.page").put("event_id",UUID.randomUUID().toString())
                .put("origin_revision",revision).put("page_index",index)
                .put("chunk_index",i).put("chunk_count",parts.length())
                .put("data",parts.getString(i)).toString().toByteArray().also { require(it.size<=65536) }
        }
    }
    // gzip-binary-v1 encodes one independent gzip member per page. The
    // transport header is outside the member and repeated on every fragment.
    fun binaryFrames(index:Int):List<ByteArray> {
        val page=page(index)
        val bytes=ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(page) }
        val member=bytes.toByteArray()
        val n=(member.size + CHUNK - 1) / CHUNK
        return List(n) { part ->
            val offset=part*CHUNK
            val length=minOf(CHUNK,member.size-offset)
            ByteBuffer.allocate(24+length).order(ByteOrder.BIG_ENDIAN)
                .putLong(revision).putLong(index.toLong())
                .putInt(part).putInt(n)
                .put(member,offset,length).array()
        }
    }
    companion object {
        const val PAGE=256*1024
        const val CHUNK=32*1024
        fun control(offer:JSONObject=trial().first):JSONObject {
            // The exact same one-item snapshot, with no deferred records.
            val single=JSONObject(offer.toString())
            single.getJSONObject("history").put("remaining_items",0)
            return single
        }
        fun trial():Pair<JSONObject,JSONArray> {
            val now=System.currentTimeMillis()/1000
            val rows=List(3) { i -> JSONObject().put("id",UUID.randomUUID().toString())
                .put("kind","assistant_text").put("text","Example memory item $i")
                .put("revision",1).put("created",now-3+i).put("task_ids",JSONArray())
                .put("expires_at",now+3600) }
            val archive=HistoryArchive(1,rows,rows.last().toString().toByteArray().size+2)
            check(archive.remaining==2 && archive.count==1)
            val offer=SkydiveSignaling.testFields(4)
            offer.getJSONObject("history").put("remaining_items",archive.remaining)
            offer.getJSONObject("state_snapshot").put("revision",archive.revision)
                .put("last_update_id",UUID.randomUUID().toString()).put("items",archive.head)
            return offer to archive.chunks(0)
        }
    }
}
