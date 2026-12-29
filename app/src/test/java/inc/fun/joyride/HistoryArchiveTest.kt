package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class HistoryArchiveTest {
    private fun row(i:Int)=JSONObject().put("id","id-$i").put("created",i/2)
        .put("text","δ🚁".repeat(65))
    private fun unpack(chunks:JSONArray):JSONArray {
        val bytes=ByteArrayOutputStream()
        for(i in 0 until chunks.length()) {
            val data=Base64.getDecoder().decode(chunks.getString(i))
            assertTrue(data.size in 1..HistoryArchive.CHUNK)
            bytes.write(data)
        }
        assertTrue(bytes.size()<=HistoryArchive.PAGE)
        return JSONArray(bytes.toByteArray().decodeToString(throwOnInvalidSequence=true))
    }
    @Test fun trialMatchesCountsAndDoesNotLoadRealHistory() {
        val (offer,chunks)=HistoryArchive.trial()
        val session=SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,false,offer).getJSONObject("session")
        assertEquals(2,session.getJSONObject("history").getInt("remaining_items"))
        val items=session.getJSONObject("state_snapshot").getJSONArray("items")
        assertEquals(1,items.length())
        assertEquals("Example memory item 2",items.getJSONObject(0).getString("text"))
        assertEquals(2,unpack(chunks).length())
        assertNotEquals(offer.getJSONObject("history").getString("id"),
            HistoryArchive.trial().first.getJSONObject("history").getString("id"))
    }
    @Test fun archiveUsesImmutableByteBoundedPagesWithStableSort() {
        val rows=List(3000,::row)
        val expected=rows.sortedWith(compareByDescending<JSONObject> { it.getDouble("created") }
            .thenBy { it.getString("id") }).map { it.getString("id") }
        val archive=HistoryArchive(14739,rows,1024)
        rows.first().put("id","changed")
        assertTrue(archive.count>=4)
        assertEquals(3000,archive.remaining+archive.head.length())
        val ids=mutableListOf<String>()
        fun collect(a:JSONArray) { repeat(a.length()) { ids.add(a.getJSONObject(it).getString("id")) } }
        collect(archive.head)
        for (i in 0 until archive.count) {
            val chunks=archive.chunks(i)
            assertEquals(chunks.toString(),archive.chunks(i).toString())
            collect(unpack(chunks))
        }
        assertEquals(expected,ids)
    }
    @Test fun invalidRecordsAreRejected() {
        for(rows in listOf(listOf(row(0),row(0)),listOf(row(0).put("attachments",JSONArray().put("x"))),
            listOf(row(0).put("text","z".repeat(HistoryArchive.PAGE))))) {
            assertThrows(IllegalArgumentException::class.java) { HistoryArchive(1,rows,128) }
        }
    }
    @Test fun singleItemControlOnlyChangesRemainingCount() {
        val trial=HistoryArchive.trial().first
        val single=HistoryArchive.control(trial)
        assertEquals(0,single.getJSONObject("history").getInt("remaining_items"))
        assertEquals(2,trial.getJSONObject("history").getInt("remaining_items"))
        single.getJSONObject("history").put("remaining_items",2)
        assertEquals(single.toString(),trial.toString())
    }
    private fun record(n:Int)=MemoryState.empty().apply {
        val snap=getJSONObject("snapshot").put("revision",25000)
        val list=snap.getJSONArray("items")
        repeat(n) { i ->
            list.put(row(i).put("revision",1).put("kind","assistant_text").put("text","Sample "+"x".repeat(210))
                .put("expires_at",3000000000L))
        }
    }
    @Test fun automaticLivePagingKeepsAllSavedItems() {
        var stored=JSONObject()
        val state=MemoryState(record(28000)) { stored=it }
        lateinit var archive:HistoryArchive
        val offer=state.begin(autoPage=true) { archive=it }
        assertEquals(25000L,archive.revision)
        assertTrue(archive.count>0)
        assertEquals(28000,archive.remaining+offer.getJSONObject("state_snapshot").getJSONArray("items").length())
        assertEquals(archive.remaining,offer.getJSONObject("history").getInt("remaining_items"))
        assertEquals(28000,stored.getJSONObject("snapshot").getJSONArray("items").length())
    }
    @Test fun automaticPagingKeepsSmallHistoriesInlineEvenIfTheySpanPages() {
        val state=MemoryState(record(1900)) {}
        val offer=state.begin(autoPage=true) { fail("paged small snapshot") }
        assertEquals(0,offer.getJSONObject("history").getInt("remaining_items"))
        assertEquals(1900,offer.getJSONObject("state_snapshot").getJSONArray("items").length())
        assertThrows(IllegalArgumentException::class.java) { state.begin(autoPage=true) }
    }
    @Test fun sizeDecisionUsesOnlyUnexpiredItems() {
        val input=record(21000)
        val items=input.getJSONObject("snapshot").getJSONArray("items")
        repeat(20000) { items.getJSONObject(it).put("expires_at",1600000000L) }
        val state=MemoryState(input) {}
        assertTrue(state.usage.bytes>=MemoryState.AUTO_PAGE_BYTES)
        val offer=state.begin(nowMs=1800000000000L,autoPage=true) { fail("paged expired history") }
        assertEquals(1000,offer.getJSONObject("state_snapshot").getJSONArray("items").length())
        assertEquals(0,offer.getJSONObject("history").getInt("remaining_items"))
    }
    @Test fun completeTransportRoundTripAtPhoneScaleIsReadOnly() {
        val input=record(28000)
        var writes=0
        val s=MemoryState(input) { writes++ }
        val before=s.usage
        assertTrue(before.bytes>8*1024*1024)
        lateinit var archive:HistoryArchive
        val offer=s.begin(preview=true) { archive=it }
        assertEquals(0,writes)
        assertEquals(25000L,s.revision)
        assertEquals(before,s.usage)
        assertEquals(28000,input.getJSONObject("snapshot").getJSONArray("items").length())
        assertEquals(archive.remaining,offer.getJSONObject("history").getInt("remaining_items"))
        val head=offer.getJSONObject("state_snapshot").getJSONArray("items")
        assertTrue(head.toString().toByteArray().size<=HistoryArchive.PAGE)
        val ids=mutableSetOf<String>()
        fun add(a:JSONArray) { repeat(a.length()) { assertTrue(ids.add(a.getJSONObject(it).getString("id"))) } }
        add(head)
        repeat(archive.count) { i ->
            val events=archive.envelopes(i)
            val chunks=JSONArray()
            for((j,bytes) in events.withIndex()) {
                assertTrue(bytes.size<=65536)
                val part=JSONObject(bytes.decodeToString())
                assertEquals("memory.history.page",part.getString("type"))
                assertEquals(25000L,part.getLong("origin_revision"))
                assertEquals(i,part.getInt("page_index"))
                assertEquals(j,part.getInt("chunk_index"))
                assertEquals(events.size,part.getInt("chunk_count"))
                chunks.put(part.getString("data"))
            }
            add(unpack(chunks))
        }
        assertEquals(28000,ids.size)
        repeat(28000) { assertTrue("id-$it" in ids) }
        assertEquals(0,writes)
    }
    @Test fun liveUpdatesKeepAllItemsAndDoNotChangeTheFrozenArchive() {
        var stored=JSONObject()
        val state=MemoryState(record(1900)) { stored=it }
        lateinit var archive:HistoryArchive
        state.begin { archive=it }
        assertEquals(1900,stored.getJSONObject("snapshot").getJSONArray("items").length())
        val last=archive.count-1
        val original=archive.chunks(last).toString()
        val update=JSONObject().put("update_id","update").put("base_revision",25000)
            .put("next_task_id",1).put("delete_item_ids",JSONArray().put("id-0"))
        assertEquals("committed",state.process(JSONObject().put("update",update)).getString("outcome"))
        assertEquals(25001L,state.revision)
        assertEquals(1899,stored.getJSONObject("snapshot").getJSONArray("items").length())
        assertEquals(original,archive.chunks(last).toString())
        assertEquals(25000L,archive.revision)
    }
    @Test fun noPartialOfferWhenAFileWouldBeOrphaned() {
        val input=record(1400)
        input.getJSONObject("snapshot").getJSONArray("files").put(JSONObject().put("id","file")
            .put("referenced_item_ids",JSONArray().put("id-0")))
        val s=MemoryState(input) { fail("mutated stored memory") }
        assertThrows(IllegalArgumentException::class.java){ s.begin(preview=true) { fail("bound unsafe archive") } }
        assertThrows(IllegalArgumentException::class.java){ s.begin(resume=true) { fail("mixed modes") } }
        assertThrows(IllegalArgumentException::class.java){ s.begin(preview=true) }
    }
    @Test fun localFailuresHaveDistinctSafeLabels() {
        val missing=row(0).apply {remove("created")}
        val err=assertThrows(PageFailure::class.java) { HistoryArchive(1,listOf(missing),200) }
        assertEquals(PageIssue.ORDER,err.issue)
        val report=ContextLog(true,false)
        report.event(1,"PAGED_OFFER",25000)
        report.event(2,"PAGE_COUNT",32)
        report.event(3,"PAGE_HEAD",700)
        report.event(4,"PAGE_DEFER",27300)
        report.event(5,"PAGE_QUEUED",0)
        report.event(6,"PAGE_DISPATCH",0)
        report.event(7,"FIELD_EXPIRES_AT")
        report.event(8,"FIELD_DO_NOT_COPY")
        val summary=report.summary()
        assertTrue(summary.contains("700 recent · 27300 deferred · 32 pages · 1 queued · 1 sent"))
        assertTrue(summary.contains("mentions expires_at"))
        assertFalse(summary.contains("do_not_copy"))
    }
    @Test fun gzipAtPhoneScalePreservesEachPageAndTheWireHeader() {
        val rows=record(28000).getJSONObject("snapshot").getJSONArray("items")
        val archive=HistoryArchive(25000,List(rows.length()) { rows.getJSONObject(it) },HistoryArchive.PAGE)
        assertTrue(archive.count>=30)
        var total=archive.head.length()
        for(i in 0 until archive.count) {
            val decoded=decodeFrames(archive,i)
            val expected=unpack(archive.chunks(i))
            assertEquals(expected.toString(),decoded.toString())
            total+=decoded.length()
        }
        assertEquals(28000,total)
    }
    private fun decodeFrames(archive:HistoryArchive,i:Int):JSONArray {
        val frames=archive.binaryFrames(i)
        val body=ByteArrayOutputStream()
        frames.forEachIndexed { j,frame ->
            assertTrue(frame.size in 25..32792)
            val buf=java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.BIG_ENDIAN)
            assertEquals(archive.revision,buf.long)
            assertEquals(i.toLong(),buf.long)
            assertEquals(j,buf.int)
            assertEquals(frames.size,buf.int)
            if(j<frames.lastIndex) assertEquals(32792,frame.size)
            body.write(frame,24,frame.size-24)
        }
        val data=body.toByteArray()
        assertEquals(31,data[0].toInt())
        assertEquals(139,data[1].toInt() and 255)
        val raw=java.util.zip.GZIPInputStream(data.inputStream()).use { it.readBytes() }
        assertTrue(raw.size<=HistoryArchive.PAGE)
        return JSONArray(raw.decodeToString(throwOnInvalidSequence=true))
    }
    @Test fun multiChunkBinaryPagesUseFullWidthBigEndianIntegers() {
        val r=java.util.Random(7)
        val rows=List(8) { i-> row(i).put("created",i)
            .put("text", Base64.getEncoder().encodeToString(ByteArray(42000).also {r.nextBytes(it)})) }
        val a=HistoryArchive(0x01020304050607L,rows,2)
        assertTrue(a.count>1)
        val frames=a.binaryFrames(1)
        assertTrue(frames.size>=4)
        val b=frames[2]
        assertArrayEquals(byteArrayOf(0,1,2,3,4,5,6,7,0,0,0,0,0,0,0,1,0,0,0,2,0,0,0,frames.size.toByte()),
            b.copyOfRange(0,24))
        assertEquals(unpack(a.chunks(1)).toString(),decodeFrames(a,1).toString())
        assertThrows(IndexOutOfBoundsException::class.java){a.binaryFrames(a.count)}
    }
    @Test fun streamCountsSurviveLogRollover() {
        val c=ContextLog(true,false)
        c.event(1,"PAGE_COUNT",32)
        c.event(2,"STREAM_GZIP")
        c.event(3,"BINARY_START")
        repeat(32) { i->
            c.event(5L+i,"PAGE_DISPATCH",i.toLong())
            c.event(5L+i,"BINARY_PARTS",3)
        }
        assertTrue(c.summary().contains("drain unconfirmed"))
        c.event(40,"BINARY_DRAIN")
        repeat(50) { c.event(41L+it,"INPUT") }
        assertTrue(c.summary().contains("32 queued · 32 sent to transport"))
        assertTrue(c.summary().contains("gzip-binary-v1 · 96 chunks · local buffer drained"))
    }
}
