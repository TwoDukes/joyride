package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class MemoryJournalTest {
    private val key=KeyGenerator.getInstance("AES").generateKey()
    private fun encode(v:JSONObject)=MemoryCipher.seal(v.toString().toByteArray(),key)
    private fun decode(v:ByteArray)=JSONObject(MemoryCipher.open(v,key).decodeToString())
    private var checkpoint=encode(MemoryState.empty())
    private var tail:ByteArray?=null
    private var writes=0
    private var failTail=false
    private var failFull=false
    private var retainTail=false
    private fun open():MemoryState {
        val journal=MemoryJournal { record,_,_,_ ->
            if(failTail) throw VaultFailure(MemoryIssue.WRITE)
            val data=encode(record)
            require(data.size<=MemoryJournal.BYTES+28)
            tail=data
        }
        val state=MemoryState(decode(checkpoint),journal) { record ->
            if(failFull) throw VaultFailure(MemoryIssue.WRITE)
            checkpoint=encode(record)
            writes++
            if(!retainTail) tail=null
        }
        tail?.let { state.recover(decode(it)) }
        return state
    }
    private fun item(i:Int,n:Int=210)=JSONObject().put("kind","assistant_text").put("revision",1)
        .put("id","item-$i").put("expires_at",3000000000L).put("text","☃ / ".plus("z".repeat(n)))
    private fun update(base:Int,row:JSONObject?=item(base))=JSONObject().put("update",JSONObject()
        .put("update_id","u$base").put("base_revision",base).put("next_task_id",1)
        .put("upsert_items",JSONArray().also { if(row!=null) it.put(row) }))
    @Test fun resumeBuild34AndCrossBothOldLimits() {
        // Simulate an older full snapshot with revision 1765 just below 512 KiB.
        val legacy=MemoryState.empty()
        val snapshot=legacy.getJSONObject("snapshot").put("revision",1765)
        val items=snapshot.getJSONArray("items")
        repeat(1600) { items.put(item(it,212)) }
        checkpoint=encode(legacy)
        assertTrue(checkpoint.size in 450000..524288)
        val s=open()
        assertEquals(1765L,s.begin().getJSONObject("state_snapshot").getLong("revision"))
        for(i in 1765 until 2550) assertEquals("committed",s.process(update(i)).getString("outcome"))
        assertEquals(2550L,s.revision)
        assertTrue(s.usage.bytes>512*1024)
        assertEquals(2385,s.usage.items)
        assertTrue(writes in 2..12)
        assertNotNull(tail)
        val next=open()
        assertEquals(s.usage,next.usage)
        assertEquals("committed",next.process(update(2549)).getString("outcome"))
        val offered=next.begin().getJSONObject("state_snapshot")
        assertEquals(2550L,offered.getLong("revision"))
        assertEquals(2385,offered.getJSONArray("items").length())
        assertEquals("item-2549",offered.getJSONArray("items").getJSONObject(2384).getString("id"))
        assertEquals(next.usage.bytes,checkpoint.size-28)
        assertNull(tail)
        assertEquals("committed",next.process(update(2550)).getString("outcome"))
        assertEquals(2551L,open().revision)
    }
    @Test fun replacingDeletingAndLargeUpdatesCountUtf8Exactly() {
        val s=open()
        s.begin()
        s.process(update(0))
        s.process(update(1,item(0,32).put("revision",2)))
        assertEquals(1,s.usage.items)
        s.process(update(2,item(2,110000)))
        assertNull(tail)
        assertEquals(checkpoint.size-28,s.usage.bytes)
        s.process(update(3,null).also { it.getJSONObject("update").put("delete_item_ids",JSONArray().put("item-0")) })
        assertEquals(1,s.usage.items)
        val next=open()
        assertEquals(s.usage,next.usage)
        val offer=next.begin().getJSONObject("state_snapshot")
        assertEquals(1,offer.getJSONArray("items").length())
        assertEquals("item-2",offer.getJSONArray("items").getJSONObject(0).getString("id"))
        // New history consumes the activity marker. Verify the exact serialized size
        // of the newly offered state independently from the prior journal replay.
        assertFalse(decode(checkpoint).has("activity"))
        assertEquals(next.usage.bytes,checkpoint.size-28)
    }
    @Test fun writeFailureDoesNotMutateIndexOrSupersedeJournal() {
        val s=open()
        s.begin()
        s.process(update(0))
        failTail=true
        assertEquals("rejected",s.process(update(1)).getString("outcome"))
        assertEquals(1L,open().revision)
        assertEquals(1,s.usage.items)
        failTail=false
        assertEquals("committed",s.process(update(1)).getString("outcome"))
        failFull=true
        assertEquals("rejected",s.process(update(2,item(2,120000))).getString("outcome"))
        assertEquals(2L,open().revision)
        assertEquals(2,s.usage.items)
        failFull=false
        retainTail=true
        assertEquals("committed",s.process(update(2,item(2,120000))).getString("outcome"))
        assertNotNull(tail)
        assertEquals(3L,open().revision)
    }
    @Test fun damagedOrMisboundTailFailsClosed() {
        val s=open()
        s.begin()
        s.process(update(0))
        val good=tail!!.clone()
        tail!![13]=(tail!![13].toInt() xor 8).toByte()
        assertThrows(java.security.GeneralSecurityException::class.java){ open() }
        tail=encode(decode(good).put("number",777))
        assertThrows(IllegalArgumentException::class.java){open()}
        tail=encode(decode(good).put("base",1))
        assertThrows(IllegalArgumentException::class.java){open()}
        tail=good
        assertEquals(1L,open().revision)
    }
    @Test fun memoryReportKeepsCountsWhenSaveTraceRollsOver() {
        val c=ContextLog(true,true)
        c.memoryUsage(MemoryUsage(524288,1599))
        c.memoryUsage(MemoryUsage(524289,1600),35)
        c.memoryUsage(MemoryUsage(525300,1601),5)
        repeat(400){c.event(10L+it,"SAVED",1766L+it)}
        val report=c.summary()
        assertTrue(report.contains("512 → 513 KiB"))
        assertTrue(report.contains("1599 → 1601"))
        assertTrue(report.contains("slowest save 35ms"))
        assertTrue(report.contains("revision 2165"))
    }
    @Test fun checkpointSurvivesJournalReplayAndSendsNoSnapshot() {
        val original=open()
        val h=original.begin().getJSONObject("history")
        assertThrows(Exception::class.java) { open().begin(resume=true) }
        repeat(131) { assertEquals("committed",original.process(update(it)).getString("outcome")) }
        assertNotNull(tail)
        val next=open()
        val offer=next.begin(resume=true)
        val session=SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,false,offer)
            .getJSONObject("session")
        val history=session.getJSONObject("history")
        assertEquals(h.getString("id"),history.getString("id"))
        assertEquals(h.getLong("number"),history.getLong("number"))
        assertTrue(history.getBoolean("resume"))
        assertFalse(session.has("state_snapshot"))
        assertFalse(session.toString().contains("item-"))
        assertEquals(2,session.getJSONObject("state_checkpoint").length())
        assertEquals(131L,session.getJSONObject("state_checkpoint").getLong("revision"))
        assertEquals("u130",session.getJSONObject("state_checkpoint").getString("last_update_id"))
        assertEquals("committed",next.process(update(130)).getString("outcome"))
        assertThrows(Exception::class.java) { open().begin(resume=true) }
        assertEquals("committed",next.process(update(131)).getString("outcome"))
        val again=open().begin(resume=true)
        assertEquals(132L,again.getJSONObject("state_checkpoint").getLong("revision"))
        assertThrows(Exception::class.java) { open().begin(resume=true) }
        val normal=open().begin()
        assertNotEquals(h.getString("id"),normal.getJSONObject("history").getString("id"))
        assertEquals(2,normal.getJSONObject("history").getInt("number"))
        val snapshot=normal.getJSONObject("state_snapshot")
        assertEquals(132,snapshot.getJSONArray("items").length())
        assertFalse(snapshot.has("historyId") || snapshot.has("activity"))
    }
    @Test fun noCheckpointFromLegacyOrFailedFirstEdit() {
        val old=open()
        old.process(update(0))
        assertThrows(Exception::class.java) { open().begin(resume=true) }
        val current=open()
        current.begin()
        failTail=true
        assertEquals("rejected",current.process(update(1)).getString("outcome"))
        assertThrows(Exception::class.java) { open().begin(resume=true) }
        assertEquals(1L,open().revision)
    }
    @Test fun expiryAndClockRollbackCannotRefreshOnReplay() {
        val s=open()
        s.begin()
        s.process(update(0))
        val at=decode(tail!!).getJSONArray("edits").getJSONObject(0).getLong("at")
        assertThrows(Exception::class.java) { open().begin(at-1,true) }
        assertThrows(Exception::class.java) { open().begin(at+MemoryState.RESUME_MS,true) }
        assertTrue(open().begin(at+MemoryState.RESUME_MS-1,true).has("state_checkpoint"))
    }
    @Test fun cannotResumeWhenExpiryWouldChangeTheSnapshot() {
        val s=open()
        s.begin()
        val expiry=System.currentTimeMillis()+60000
        s.process(update(0,item(0).put("expires_at",expiry)))
        assertThrows(Exception::class.java) { open().begin(expiry,true) }
        assertEquals(1,open().usage.items)
        assertEquals(0,open().begin(expiry).getJSONObject("state_snapshot").getJSONArray("items").length())
    }
    @Test fun checkpointMustBeExclusiveAndRequestResume() {
        val s=open()
        s.begin()
        s.process(update(0))
        val m=open().begin(resume=true)
        fun signal()=SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,false,m)
        m.put("state_snapshot",JSONObject())
        assertThrows(IllegalArgumentException::class.java) { signal() }
        m.remove("state_snapshot")
        m.getJSONObject("history").put("resume",false)
        assertThrows(IllegalArgumentException::class.java) { signal() }
        m.remove("history")
        assertThrows(IllegalArgumentException::class.java) { signal() }
    }
    @Test fun checkpointSummaryStaysVisibleDuringLongSessions() {
        val c=ContextLog(false,true)
        c.event(1,"CHECKPOINT_OFFER",131)
        c.event(2,"CHECKPOINT_MATCH",131)
        repeat(100) { c.event(it+3L,"SAVED",it+132L) }
        assertTrue(c.summary().contains("Memory checkpoint matched r131 · 100 save receipts"))
    }
    @Test fun restoreLargePagedHistoryWithOldAndNewRecords() {
        val initial=MemoryState.empty()
        val s=initial.getJSONObject("snapshot").put("revision",14739)
        repeat(34000){ s.getJSONArray("items").put(item(it,170)) }
        checkpoint=encode(initial)
        assertTrue(checkpoint.size>8*1024*1024)
        val pages=arrayOfNulls<ByteArray>(MemoryJournal.PAGES)
        var full=0
        fun restore():MemoryState {
            val journal=MemoryJournal(MemoryJournal.PAGES) { data,_,_,_ ->
                pages[data.getInt("page")]=encode(data)
            }
            return MemoryState(decode(checkpoint),journal) { record ->
                full++
                checkpoint=encode(record)
                pages.fill(null)
            }.also { it.recoverPages(pages.map { data -> data?.let(::decode) }) }
        }
        var state=restore()
        state.begin()
        repeat(380) { i ->
            assertEquals("committed",state.process(update(14739+i,item(34000+i))).getString("outcome"))
        }
        assertEquals(1,full)
        assertEquals(3,pages.count { it!=null })
        val middle=pages[1]!!
        pages[1]=null
        assertThrows(IllegalArgumentException::class.java){ restore() }
        pages[1]=pages[0]
        assertThrows(IllegalArgumentException::class.java){ restore() }
        pages[1]=middle
        state=restore()
        assertEquals(15119L,state.revision)
        val offer=state.begin().getJSONObject("state_snapshot")
        assertEquals(34380,offer.getJSONArray("items").length())
        assertEquals("item-34379",offer.getJSONArray("items").getJSONObject(34379).getString("id"))
        assertEquals(2,full)
        assertTrue(pages.all {it==null})
        assertEquals("committed",state.process(update(15119,null)).getString("outcome"))
        assertEquals(15120L,restore().revision)
    }

    @Test fun failedRotationAndCheckpointCleanup() {
        val pages=arrayOfNulls<JSONObject>(2)
        var block=true
        val journal=MemoryJournal(2) { data,_,_,_ ->
            val slot=data.getInt("page")
            if(block && slot==1) throw VaultFailure(MemoryIssue.WRITE)
            pages[slot]=data
        }
        val state=MemoryState(decode(checkpoint),journal) { checkpoint=encode(it) }
        state.begin()
        assertEquals("committed",state.process(update(0,item(0,60000))).getString("outcome"))
        assertEquals("rejected",state.process(update(1,item(1,60000))).getString("outcome"))
        assertEquals(1L,state.revision)
        block=false
        assertEquals("committed",state.process(update(1,item(1,60000))).getString("outcome"))
        val old=JSONObject(pages[0].toString()).apply { remove("page") }
        fun replay()=MemoryState(decode(checkpoint)) {}.apply { recoverPages(listOf(old,pages[1])) }
        assertEquals(2L,replay().revision)
        assertEquals("committed",state.process(update(2,item(2,60000))).getString("outcome"))
        assertEquals(3L,replay().revision)
    }
    @Test fun freshStartAndTestsNeverUseTheVault() {
        for(enabled in listOf(false,true)) for(voice in listOf(false,true))
            for(fastest in listOf(false,true)) for(probe in 0..5) for(fresh in listOf(false,true)) {
                val allowed=listOf(enabled,voice,fastest,probe,fresh)==listOf(true,true,false,0,false)
                assertEquals(allowed,MemoryVault.include(enabled,voice,fastest,probe,fresh))
            }
    }

    @Test fun sixThousandSmallSavesRotateAndRecoverAfterTwoCheckpoints() {
        val pages=arrayOfNulls<JSONObject>(MemoryJournal.PAGES)
        val journal=MemoryJournal(MemoryJournal.PAGES) { data,_,_,_ ->
            pages[data.getInt("page")]=data
        }
        var checkpoints=0
        val state=MemoryState(MemoryState.empty(),journal) { full ->
            checkpoints++
            checkpoint=encode(full)
            pages.fill(null)
        }
        state.begin()
        repeat(6000) { i ->
            assertEquals("committed",state.process(update(i)).getString("outcome"))
        }
        assertEquals(3,checkpoints) // initial offer and two rotations
        val replay=MemoryState(decode(checkpoint)) { fail("recovery must be read-only") }
        replay.recoverPages(pages.toList())
        assertEquals(6000L,replay.revision)
        assertEquals(state.usage,replay.usage)
        assertEquals(6000,replay.usage.items)
    }
}
