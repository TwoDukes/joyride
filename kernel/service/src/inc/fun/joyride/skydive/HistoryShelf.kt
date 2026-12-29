package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.Key
import java.security.MessageDigest
import java.util.Base64

internal object StorageBudget {
    const val KEY = "storage_mib"
    const val DEFAULT = 256
    const val ROWS = 1_048_576
    // Tasks and files are sent inline. Always reserve room for one history page.
    const val RECORDS = 8192
    const val STARTUP = MemoryState.AUTO_PAGE_BYTES - HistoryArchive.PAGE
    const val MIB = 1024 * 1024
    val choices = listOf(32, 64, 128, DEFAULT)
    fun bytes(mib: Int) = (if (mib in choices) mib else DEFAULT) * MIB
}

// Files are immutable. Only an authenticated checkpoint supplies their names,
// sort ranges, byte counts and compact lookup index. No plaintext sidecars.
internal class PageFiles(private val dir: File, private val key: Key,
                        val budget: Int = StorageBudget.bytes(StorageBudget.DEFAULT),
                        private val writable: () -> Boolean = { true }) {
    private val pattern = Regex("[A-Za-z0-9_-]{43}")
    private val pinned = mutableSetOf<String>()
    private fun name(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun file(id: String): File {
        require(pattern.matches(id))
        return File(dir,id)
    }
    fun checkFile(id: String, size: Int) {
        check(file(id).length() == size + 28L)
    }
    fun load(id: String, size: Int): ByteArray {
        checkFile(id,size)
        val encrypted = file(id).readBytes()
        check(name(encrypted) == id)
        return MemoryCipher.open(encrypted,key).also { check(it.size == size) }
    }
    fun create(data: ByteArray): String {
        check(writable() && data.size in 3..HistoryArchive.PAGE)
        check(dir.isDirectory || dir.mkdirs())
        val encrypted = MemoryCipher.seal(data,key)
        val id = name(encrypted)
        val destination = file(id)
        check(destination.createNewFile())
        FileOutputStream(destination).use { out -> out.write(encrypted); out.fd.sync() }
        check(destination.readBytes().contentEquals(encrypted))
        return id
    }
    fun pin(shelf: HistoryShelf) { pinned.addAll(shelf.ids()) }
    // Called only after an atomic checkpoint has replaced its predecessor.
    // The original pages of this live call must remain readable until it ends.
    fun collect(shelf: HistoryShelf) = synchronized(MemoryVault) {
        if (!writable()) return@synchronized
        val keep = shelf.ids() + pinned
        dir.listFiles()?.forEach { if (pattern.matches(it.name) && it.name !in keep) it.delete() }
        Unit
    }
}

private data class Order(val time: Double, val id: String): Comparable<Order> {
    override fun compareTo(other: Order): Int =
        other.time.compareTo(time).takeIf { it != 0 } ?: id.compareTo(other.id)
    fun json() = JSONArray().put(time).put(id)
    companion object {
        fun of(row: JSONObject): Order {
            val id=row.opt("id") as? String
            if (id==null || id.length !in 1..256 || !id.all { it.code in 33..126 }) throw PageFailure(PageIssue.ID)
            val time=(row.opt("created") as? Number)?.toDouble()
            if (time==null || !time.isFinite()) throw PageFailure(PageIssue.ORDER)
            if (!row.isNull("attachments") && row.optJSONArray("attachments")?.length()!=0) throw PageFailure(PageIssue.MEDIA)
            return Order(time,id)
        }
        fun read(pair: JSONArray) = Order(pair.getDouble(0),pair.getString(1))
    }
}

private class Block(val id: String, val length: Int, val first: Order, val last: Order,
                    val expiry: Double, val hashes: IntArray, val read: () -> ByteArray) {
    val count get() = hashes.size
    fun mayContain(key: String) = hashes.binarySearch(key.hashCode()) >= 0
    fun array() = JSONArray(read().decodeToString(throwOnInvalidSequence=true)).also { check(it.length()==count) }
    fun metadata(): JSONObject {
        check(id.isNotEmpty())
        val bytes=ByteBuffer.allocate(count*4)
        bytes.asIntBuffer().put(hashes)
        return JSONObject().put("key",id).put("size",length).put("first",first.json()).put("last",last.json())
            .put("until",expiry).put("index",Base64.getEncoder().encodeToString(bytes.array()))
    }
    companion object {
        fun open(meta: JSONObject, files: PageFiles): Block {
            val id=meta.getString("key")
            val length=meta.getInt("size")
            require(length in 3..HistoryArchive.PAGE)
            files.checkFile(id,length)
            val bytes=Base64.getDecoder().decode(meta.getString("index"))
            require(bytes.isNotEmpty() && bytes.size%4==0 && bytes.size<=length)
            val hashes=IntArray(bytes.size/4)
            ByteBuffer.wrap(bytes).asIntBuffer().get(hashes)
            return Block(id,length,Order.read(meta.getJSONArray("first")),Order.read(meta.getJSONArray("last")),
                meta.getDouble("until"),hashes) { files.load(id,length) }
        }
        // Keep the full byte array out of persistent reader closures.
        fun make(files: PageFiles, data: ByteArray, preview: Boolean, first: Order, last: Order,
                 expiry: Double, hashes: IntArray): Block {
            val length=data.size
            if(preview) return Block("",length,first,last,expiry,hashes) { data }
            val id=files.create(data)
            return Block(id,length,first,last,expiry,hashes) { files.load(id,length) }
        }
    }
}

/** Sorted copy-on-write pages. Only hot edits and pages touched by them or expiry
 * are decoded when packing. A hash hit is always confirmed against the full ID. */
internal class HistoryShelf private constructor(private val blocks: List<Block>) {
    val count=blocks.sumOf { it.count }
    val rowBytes=blocks.sumOf { it.length - it.count - 1 }
    val pageCount get()=blocks.size
    init {
        require(count<=StorageBudget.ROWS && rowBytes>=0)
        for(i in blocks.indices) {
            require(blocks[i].first<=blocks[i].last)
            if(i>0) require(blocks[i-1].last<blocks[i].first)
        }
    }
    fun ids()=blocks.mapTo(mutableSetOf()) { it.id }
    fun metadata()=JSONArray().also { a -> blocks.forEach { a.put(it.metadata()) } }
    fun page(index: Int)=blocks[index].read()
    fun head()=blocks.first().array()
    fun inline(): JSONArray {
        require(rowBytes+count+1<=MemoryState.AUTO_PAGE_BYTES)
        val rows=JSONArray()
        for(block in blocks) {
            val page=block.array()
            repeat(page.length()) { rows.put(page.getJSONObject(it)) }
        }
        return rows
    }
    // At most one decoded lookup page per live index. Streaming uses the
    // immutable bytes directly and never shares mutable JSON with the writer.
    private var cached: Block?=null
    private var rowsById: Map<String,JSONObject> = emptyMap()
    fun lookup(id: String): JSONObject? {
        for(block in blocks) if(block.mayContain(id)) {
            if(cached!==block) {
                val page=block.array()
                rowsById=(0 until page.length()).associate { i ->
                    val row=page.getJSONObject(i)
                    row.getString("id") to row
                }
                cached=block
            }
            rowsById[id]?.let { return it }
        }
        return null
    }
    fun pack(files: PageFiles, rows: Sequence<JSONObject>, retired: Set<String>,
             now: Long?, preview: Boolean): HistoryShelf {
        val sorted=rows.map { Order.of(it) to it }.sortedBy { it.first }.iterator()
        var next=if(sorted.hasNext()) sorted.next() else null
        val output=mutableListOf<Block>()
        val buffer=ByteArrayOutputStream()
        val keys=mutableListOf<Int>()
        var first: Order?=null
        var last: Order?=null
        var expiry=Double.MAX_VALUE
        var previewBytes=0
        fun flush() {
            if(keys.isEmpty()) return
            buffer.write(']'.code)
            if(preview) {
                previewBytes+=buffer.size()
                if(previewBytes>MemoryState.MAX) throw PageFailure(PageIssue.SIZE)
            }
            output.add(Block.make(files,buffer.toByteArray(),preview,first!!,last!!,expiry,
                keys.toIntArray().also { it.sort() }))
            keys.clear(); buffer.reset(); first=null; last=null; expiry=Double.MAX_VALUE
        }
        fun add(order: Order,row: JSONObject) {
            val until=expiryMs(row)
            if(now!=null && until<=now) return
            val bytes=row.toString().toByteArray()
            if(bytes.size+2>HistoryArchive.PAGE) throw PageFailure(PageIssue.ROW)
            if(buffer.size()+bytes.size+2>HistoryArchive.PAGE) flush()
            if(first==null) first=order else require(last!!<order)
            last=order
            expiry=minOf(expiry,until)
            buffer.write(if(keys.isEmpty()) '['.code else ','.code)
            buffer.write(bytes)
            keys.add(order.id.hashCode())
        }
        fun before(bound: Order?) {
            while(next!=null && (bound==null || next!!.first<bound)) {
                val row=next!!
                add(row.first,row.second)
                next=if(sorted.hasNext()) sorted.next() else null
            }
        }
        for(block in blocks) {
            before(block.first)
            if(buffer.size()>=HistoryArchive.PAGE/2) flush()
            if(keys.isEmpty() && (next==null || next!!.first>block.last) &&
                (now==null || block.expiry>now) && retired.none { block.mayContain(it) }) {
                output.add(block)
                continue
            }
            val old=block.array()
            repeat(old.length()) {
                val row=old.getJSONObject(it)
                val order=Order.of(row)
                before(order)
                if(order.id !in retired) add(order,row)
            }
            if(buffer.size()>=HistoryArchive.PAGE/2) flush()
        }
        before(null)
        flush()
        return HistoryShelf(output)
    }
    companion object {
        val EMPTY=HistoryShelf(emptyList())
        fun checkRow(row:JSONObject) { Order.of(row) }
        fun expiryMs(row: JSONObject): Double {
            val time=(row.get("expires_at") as Number).toDouble()
            return when(time) {
                in 0.0..9_999_999_999.0 -> time*1000
                in 1.0e12..9_999_999_999_999.0 -> time
                else -> throw IllegalArgumentException()
            }
        }
        fun open(array: JSONArray,files: PageFiles): HistoryShelf {
            require(array.length()<=65536)
            return HistoryShelf(List(array.length()) { Block.open(array.getJSONObject(it),files) })
        }
    }
}
