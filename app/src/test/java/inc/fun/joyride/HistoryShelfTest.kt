package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator
import java.util.zip.GZIPInputStream
import java.io.ByteArrayOutputStream

class HistoryShelfTest {
    @get:Rule val folder = TemporaryFolder()
    private val key=KeyGenerator.getInstance("AES").generateKey()
    private val dir get()=folder.root.resolve("pages")
    private val longText="stored-private-text"+"x".repeat(183)
    private fun row(i:Int,ver:Int=1,text:String=longText)=JSONObject().put("id","row-$i")
        .put("created",i).put("revision",ver).put("kind","assistant_text").put("text",text)
        .put("expires_at",3000000000L)
    private fun edit(rev:Long, rows:JSONArray=JSONArray(), delete:JSONArray=JSONArray())=JSONObject()
        .put("update",JSONObject().put("base_revision",rev).put("update_id","event-$rev").put("next_task_id",1)
        .put("upsert_items",rows).put("delete_item_ids",delete))
    private fun legacy(n:Int):JSONObject {
        val root=MemoryState.empty()
        val s=root.getJSONObject("snapshot").put("revision",25000)
        val rows=s.getJSONArray("items")
        repeat(n) { rows.put(row(it)) }
        return root
    }
    private fun fromWire(archive:HistoryArchive, page:Int):JSONArray {
        val bytes=ByteArrayOutputStream()
        for(frame in archive.binaryFrames(page)) bytes.write(frame,24,frame.size-24)
        return JSONArray(GZIPInputStream(bytes.toByteArray().inputStream()).use { it.readBytes() }.decodeToString())
    }
    private var disk=MemoryState.empty()
    private var fail=false
    private var writes=0
    private fun open(journal:MemoryJournal?=null, cap:Int=256, readOnly:Boolean=false):MemoryState {
        val decoded=MemoryState.unpack(JSONObject(disk.toString()))
        return MemoryState(decoded,journal,PageFiles(dir,key,StorageBudget.bytes(cap)) { !readOnly }) {
            check(!readOnly && !fail)
            disk=it
            writes++
        }
    }
    @Test fun legacyMigrationCrossesBothOldLimitsAndEveryRowSurvivesStreaming() {
        disk=legacy(24000)
        val old=disk.toString().toByteArray().size
        assertTrue(old in 6*StorageBudget.MIB..MemoryState.MAX)
        val state=open()
        lateinit var origin: HistoryArchive
        val offer=state.begin(autoPage=true) { origin=it }
        assertEquals(25000L,origin.revision)
        assertTrue(offer.toString().toByteArray().size<300000)
        assertFalse(offer.toString().contains("local_pages"))
        assertEquals(2,disk.getInt("format"))
        assertTrue(disk.toString().toByteArray().size<old/10)
        assertTrue(dir.listFiles()!!.none { it.readBytes().decodeToString().contains("stored-private-text") })
        val before=origin.chunks(origin.count-1).toString()
        for (first in 24000 until 70000 step 1000) {
            val batch=JSONArray()
            repeat(1000) { batch.put(row(first+it)) }
            val receipt=state.process(edit(state.revision,batch))
            assertEquals(state.failure?.describe(),"committed",receipt.getString("outcome"))
        }
        assertTrue(state.usage.bytes>16*StorageBudget.MIB)
        assertEquals(70000,state.usage.items)
        assertEquals(state.usage,open().usage)
        val change=edit(state.revision,JSONArray().put(row(4,2,"changed")),JSONArray().put("row-1"))
        assertEquals("committed",state.process(change).getString("outcome"))
        assertEquals(69999,state.usage.items)
        assertEquals(before,origin.chunks(origin.count-1).toString())
        val restart=open()
        assertEquals(state.usage,restart.usage)
        assertEquals("committed",restart.process(change).getString("outcome"))
        assertEquals(state.revision,restart.revision)
        lateinit var archive:HistoryArchive
        val resumed=restart.begin(autoPage=true) { archive=it }
        assertEquals(69999,archive.remaining+archive.head.length())
        assertEquals(archive.remaining,resumed.getJSONObject("history").getInt("remaining_items"))
        var expected=69999
        fun visit(a:JSONArray) {
            repeat(a.length()) {
                if(expected==1) expected--
                val item=a.getJSONObject(it)
                assertEquals("row-$expected",item.getString("id"))
                if(expected==4) assertEquals("changed",item.getString("text"))
                expected--
            }
        }
        visit(archive.head)
        repeat(archive.count) { visit(fromWire(archive,it)) }
        assertEquals(-1,expected)
        println("Large restore: ${restart.usage.bytes} bytes, ${restart.usage.items} rows, ${archive.count} deferred pages")
    }

    @Test fun previewAndFailedCheckpointLeaveOriginalReadable() {
        disk=legacy(21000)
        val state=open(readOnly=true)
        state.begin(preview=true) { assertTrue(it.count>1) }
        assertFalse(dir.exists())
        assertEquals(0,writes)
        fail=true
        assertThrows(IllegalStateException::class.java) { open().begin(autoPage=true) {} }
        assertEquals(0,writes)
        fail=false
        open().begin(autoPage=true) {}
        val old=open()
        val files=dir.list()!!.toSet()
        open(readOnly=true).begin(preview=true) { assertTrue(it.remaining>0) }
        assertEquals(files,dir.list()!!.toSet())
        fail=true
        assertEquals("rejected",old.process(edit(old.revision,JSONArray().put(row(10,2)))).getString("outcome"))
        assertEquals(25000L,old.revision)
        assertEquals(old.usage,open().usage)
        assertEquals(25000L,open().revision)
    }

    @Test fun sparseJournalCanEditAndRemoveOldRowsAcrossRestarts() {
        disk=legacy(21000)
        val tails=mutableListOf<JSONObject>()
        val journal=MemoryJournal { tail,_,_,_ -> tails.add(tail) }
        val s=open(journal)
        s.begin(autoPage=true) {}
        val msg=edit(s.revision,JSONArray().put(row(77,2,"edited 🚁")),JSONArray().put("row-11"))
        assertEquals("committed",s.process(msg).getString("outcome"))
        assertEquals("rejected",s.process(edit(s.revision,JSONArray().put(row(77,2)))).getString("outcome"))
        assertEquals(1,writes)
        val restored=open()
        restored.recoverPages(tails)
        assertEquals(s.usage,restored.usage)
        assertEquals(20999,restored.usage.items)
        restored.begin(autoPage=true) {}
        val after=open()
        assertEquals(restored.usage,after.usage)
        assertEquals(25001L,after.revision)
        assertEquals("committed",after.process(edit(after.revision,JSONArray().put(row(11,1)))).getString("outcome"))
        assertEquals(21000,open().usage.items)
    }

    @Test fun expiryCompactsWithoutChangingCheckpointOrRemovingLiveItems() {
        disk=legacy(21000)
        val rows=disk.getJSONObject("snapshot").getJSONArray("items")
        repeat(20500) { rows.getJSONObject(it).put("expires_at",2100000000L) }
        val s=open()
        s.begin(1900000000000L,autoPage=true) {}
        val next=open()
        val offer=next.begin(2200000000000L,autoPage=true) { fail("small restore should stay inline") }
        assertEquals(500,offer.getJSONObject("state_snapshot").getJSONArray("items").length())
        assertEquals(500,open().usage.items)
        assertEquals(25000L,open().revision)
    }

    @Test fun swappedOrMissingFilesStopReads() {
        val f=PageFiles(dir,key)
        val shelf=HistoryShelf.EMPTY.pack(f,(0..3600).asSequence().map { row(it) },emptySet(),null,false)
        val index=shelf.metadata()
        val page=dir.resolve(index.getJSONObject(1).getString("key"))
        val corrupted=page.readBytes()
        corrupted[45]=(corrupted[45].toInt() xor 1).toByte()
        page.writeBytes(corrupted)
        assertThrows(IllegalStateException::class.java) { shelf.page(1) }
        page.delete()
        assertThrows(IllegalStateException::class.java) { HistoryShelf.open(index,f) }
    }

    @Test fun idHashCollisionsAndNewSortPositionsAreExact() {
        val f=PageFiles(dir,key)
        val rows=sequenceOf(row(1).put("id","Aa"),row(2).put("id","BB"),row(3))
        assertEquals("Aa".hashCode(),"BB".hashCode())
        val shelf=HistoryShelf.EMPTY.pack(f,rows,emptySet(),null,false)
        assertEquals(1,shelf.lookup("Aa")!!.getInt("created"))
        assertEquals(2,shelf.lookup("BB")!!.getInt("created"))
        val moved=shelf.pack(f,sequenceOf(row(10,2).put("id","Aa")),setOf("Aa"),null,false)
        assertEquals(3,moved.count)
        assertEquals("Aa",moved.head().getJSONObject(0).getString("id"))
        assertEquals(2,moved.lookup("BB")!!.getInt("created"))
    }
    @Test fun capacityWarningsAndFallback() {
        assertEquals(256*StorageBudget.MIB,StorageBudget.bytes(0))
        assertEquals(32*StorageBudget.MIB,StorageBudget.bytes(32))
        assertTrue(MemoryUsage(90,2,100,100).nearLimit)
        assertTrue(MemoryUsage(10,90,100,100).nearLimit)
        assertFalse(MemoryUsage(89,89,100,100).nearLimit)
    }

    @Test fun near256MiBUsesASmallManifestAndRejectsOverflowWithoutLosingLastRevision() {
        val store=PageFiles(dir,key)
        val payload="x".repeat(209500)
        val shelf=HistoryShelf.EMPTY.pack(store,(0 until 1280).asSequence().map { row(it,text=payload) },
            emptySet(),null,false)
        val root=MemoryState.empty()
        root.getJSONObject("snapshot").put("revision",82000)
        disk=JSONObject().put("format",2).put("record",root).put("pages",shelf.metadata())
        val s=open()
        assertTrue(s.usage.nearLimit)
        assertTrue(s.usage.bytes in (255*StorageBudget.MIB)..(256*StorageBudget.MIB-500))
        lateinit var archive:HistoryArchive
        val offer=s.begin(autoPage=true) { archive=it }
        assertTrue(disk.toString().toByteArray().size<StorageBudget.MIB)
        assertEquals(1279,archive.count)
        assertEquals(1279,offer.getJSONObject("history").getInt("remaining_items"))
        assertEquals("row-0",fromWire(archive,1278).getJSONObject(0).getString("id"))
        assertEquals("row-1278",fromWire(archive,0).getJSONObject(0).getString("id"))
        val prior=s.usage
        val result=s.process(edit(82000,JSONArray().put(row(1280,text="z".repeat(252000)))))
        assertEquals("rejected",result.getString("outcome"))
        assertEquals(MemoryIssue.SIZE,s.failure!!.issue)
        assertEquals(82000L,open().revision)
        assertEquals(prior,open().usage)
        assertEquals("committed",s.process(edit(82000,delete=JSONArray().put("row-22"))).getString("outcome"))
        assertEquals(82001L,open().revision)
        println("Near limit: ${prior.bytes} bytes, ${archive.count} deferred pages")
    }

    @Test fun legacyJournalReplayMigratesOnlyAfterSuccessfulBegin() {
        disk=legacy(21000)
        val entry=JSONObject().put("at",1900000000000L).put("change",
            edit(25000,JSONArray().put(row(22001))).getJSONObject("update"))
        val tail=JSONObject().put("number",0).put("base",25000).put("edits",JSONArray().put(entry))
        val state=open()
        state.recoverPages(listOf(tail))
        assertEquals(0,writes)
        assertEquals(21001,state.usage.items)
        state.begin(autoPage=true) {}
        val recovered=open()
        recovered.recoverPages(listOf(tail))
        assertEquals(25001L,recovered.revision)
        assertEquals(state.usage,recovered.usage)
    }

    private fun task(i:Int, size:Int=5)=JSONObject().put("id",i).put("title","Task")
        .put("request","x".repeat(size)).put("state","done").put("source","typed")
    private fun file(i:Int)=JSONObject().put("id","file-$i").put("revision",1)
        .put("owner_task_id",i).put("ciphertext","opaque")
    private fun records(count:Int) {
        val snapshot=disk.getJSONObject("snapshot").put("next_task_id",count+1)
        for (id in 1..count) {
            snapshot.getJSONArray("tasks").put(task(id))
            snapshot.getJSONArray("files").put(file(id))
        }
    }

    @Test fun journalAcrossOldTaskAndFileCeilingSurvivesColdRestartAndPaging() {
        disk=legacy(22000)
        records(2048)
        lateinit var tail: JSONObject
        val state=open(MemoryJournal { page,stats,tasks,files ->
            assertEquals(2049,tasks)
            assertEquals(2049,files)
            assertEquals(tasks,stats.tasks)
            assertEquals(files,stats.files)
            tail=JSONObject(page.toString())
        })
        state.begin(autoPage=true) {}
        val change=edit(state.revision)
        change.getJSONObject("update").put("next_task_id",2050)
            .put("upsert_tasks",JSONArray().put(task(2049)))
            .put("upsert_files",JSONArray().put(file(2049)))
        assertEquals("committed",state.process(change).getString("outcome"))
        val restored=open()
        restored.recoverPages(listOf(tail))
        assertEquals(state.usage,restored.usage)
        val wire=restored.begin(autoPage=true) {}.getJSONObject("state_snapshot")
        assertEquals(2049,wire.getJSONArray("tasks").length())
        assertEquals(2049,wire.getJSONArray("files").length())
        assertEquals(restored.usage,open().usage)
        assertEquals(restored.revision,open().revision)
    }

    @Test fun taskAndFileOverflowRejectAtomicallyAndShowDistinctReasons() {
        val limit=StorageBudget.RECORDS
        records(limit)
        val state=open()
        assertEquals("Task count",state.usage.warning)
        assertEquals("File count",state.usage.copy(tasks=0).warning)
        for ((name,issue) in listOf("tasks" to MemoryIssue.TASK_LIMIT,"files" to MemoryIssue.FILE_LIMIT)) {
            val next=edit(0)
            next.getJSONObject("update").put("next_task_id",limit+2)
                .put("upsert_"+name,JSONArray().put(if(name=="tasks") task(limit+1) else file(limit+1)))
            assertEquals("rejected",state.process(next).getString("outcome"))
            assertEquals(issue,state.failure?.issue)
            assertEquals(0L,state.revision)
            assertEquals(0,writes)
        }
    }

    @Test fun startupWarningAndFailureAreIndependentOfTotalStorage() {
        val snapshot=disk.getJSONObject("snapshot").put("next_task_id",16)
        for(i in 1..15) snapshot.getJSONArray("tasks").put(task(i,390000))
        val state=open()
        assertTrue(state.usage.bytes<state.usage.budget/10)
        assertEquals("Startup data",state.usage.warning)
        val next=edit(0)
        next.getJSONObject("update").put("next_task_id",17)
            .put("upsert_tasks",JSONArray().put(task(16,400000)))
        assertEquals("rejected",state.process(next).getString("outcome"))
        assertEquals(MemoryIssue.STARTUP_LIMIT,state.failure?.issue)
        assertEquals(0L,state.revision)
        assertEquals(0,writes)
    }
}
