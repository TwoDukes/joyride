package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import org.json.JSONArray
import java.util.Base64

class MemoryTest {
    private var disk = MemoryState.empty()
    private var fail=false
    private var writes=0
    private fun load()=MemoryState(JSONObject(disk.toString())) {
        if(fail) throw java.io.IOException()
        writes++
        disk=JSONObject(it.toString())
    }
    private fun message(base:Int=0)=JSONObject().put("update",JSONObject().put("base_revision",base)
        .put("update_id","u$base").put("next_task_id",2)
        .put("upsert_tasks",JSONArray("""[{"id":1,"title":"Test","source":"spoken_summary","state":"active","request":"Example task","created":0}]"""))
        .put("upsert_files",JSONArray("""[{"id":"f","revision":${base+1},"owner_task_id":1,"ciphertext":"opaque"}]""")))
    private fun chunk(i:Int,raw:String,updateId:String="u0")=JSONObject().put("chunk",JSONObject()
        .put("index",i).put("count",2).put("update_id",updateId)
        .put("data",Base64.getEncoder().encodeToString(raw.toByteArray())))
    @Test fun authenticatedVaultBytes() {
        val keys=javax.crypto.KeyGenerator.getInstance("AES")
        val key=keys.generateKey()
        val plain=message().toString().toByteArray()
        val data=MemoryCipher.seal(plain,key)
        assertArrayEquals(plain,MemoryCipher.open(data,key))
        assertFalse(data.contentEquals(MemoryCipher.seal(plain,key)))
        assertThrows(java.security.GeneralSecurityException::class.java) {MemoryCipher.open(data,keys.generateKey())}
        data[15]=(data[15].toInt() xor 1).toByte()
        assertThrows(java.security.GeneralSecurityException::class.java) {MemoryCipher.open(data,key)}
    }
    @Test fun expiredItemsStayOffWire() {
        val update=message()
        val items=JSONArray("""[{"id":"a","revision":1,"kind":"assistant_text","expires_at":3000000000},{"id":"b","revision":1,"kind":"user_text","expires_at":3000000010000}]""")
        update.getJSONObject("update").put("upsert_items",items)
        assertEquals("committed",load().process(update).getString("outcome"))
        val sent=load().begin(3000000000000L).getJSONObject("state_snapshot").getJSONArray("items")
        assertEquals(1,sent.length())
        assertEquals("b",sent.getJSONObject(0).getString("id"))
        assertEquals(1,disk.getJSONObject("snapshot").getJSONArray("items").length())
        disk.getJSONObject("snapshot").getJSONArray("files").getJSONObject(0).put("referenced_item_ids",JSONArray().put("b"))
        assertThrows(IllegalArgumentException::class.java) {load().begin(3000000010000L)}
    }
    private fun legacyDeferred() = JSONObject().put("ids",JSONArray()).put("visible_count",0)
        .put("submission_ids",JSONArray()).put("wire_bytes",0)
    @Test fun noDeferredTasksOnProbesOrCalls() {
        for(i in listOf(3,4)) {
            val new=SkydiveSignaling.testFields(i).getJSONObject("state_snapshot")
            assertEquals(setOf("tasks","items","files","version","revision","next_task_id","deferred_files"),
                new.keys().asSequence().toSet())
            assertFalse(new.has("deferred_tasks"))
        }
        val s=load()
        assertFalse(s.begin().getJSONObject("state_snapshot").has("deferred_tasks"))
        assertEquals("committed",s.process(message()).getString("outcome"))
        disk.getJSONObject("snapshot").put("deferred_tasks",legacyDeferred())
        val updated=load().begin().getJSONObject("state_snapshot")
        assertFalse(updated.has("deferred_tasks"))
        assertFalse(disk.getJSONObject("snapshot").has("deferred_tasks"))
        assertEquals(1,updated.getInt("revision"))
        assertEquals(1,updated.getJSONArray("tasks").length())
        assertEquals("u0",updated.getString("last_update_id"))
        assertEquals("committed",load().process(message()).getString("outcome"))
    }
    @Test fun preserveUnknownOrNonemptyDeferredRecords() {
        for (value in listOf(legacyDeferred().put("visible_count",1),legacyDeferred().put("ids",JSONArray().put(2)),
            legacyDeferred().put("new_field",1),legacyDeferred().put("wire_bytes",90))) {
            disk.getJSONObject("snapshot").put("deferred_tasks",value)
            assertThrows(Exception::class.java) {load().begin()}
            assertEquals(0,writes)
        }
    }
    @Test fun combinedProbeReportsNoStorageOrActivation() {
        val c=ContextLog(true,false)
        c.event(0,"TEST_OFFER",0); c.event(10,"CREATED"); c.event(11,"TEST_MATCH",0)
        assertTrue(c.summary().contains("test matched r0 · 0 save receipts"))
        assertFalse(c.summary().contains("activated"))
    }
    @Test fun oneShotFieldsNeverLoadSavedMemory() {
        for (i in 1..4) {
            val m=SkydiveSignaling.testFields(i)
            val req=SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,false,m)
            val session=req.getJSONObject("session")
            assertEquals(i==2 || i==4,session.has("history"))
            assertEquals(i==3 || i==4,session.has("state_snapshot"))
            if(session.has("state_snapshot")) {
                assertEquals(0,session.getJSONObject("state_snapshot").getInt("revision"))
                assertEquals(0,session.getJSONObject("state_snapshot").getJSONArray("tasks").length())
            }
            assertFalse(session.has("model"))
        }
        assertThrows(IllegalArgumentException::class.java){ SkydiveSignaling.testFields(5) }
        assertEquals(0,writes)
    }
    @Test fun messageTimelineAndPrivacy() {
        val c=ContextLog(true,false)
        c.event(20,"RX",1); c.frame(25); c.frame(37); c.event(28,"FRAME_OK")
        c.event(31,"RX",10); c.event(32,"FIELD_HISTORY"); c.event(32,"ISSUE_UNSUPPORTED")
        c.event(33,"FIELD_PRIVATE"); c.event(33,"ISSUE_PRIVATE"); c.event(34,"FAULT",3)
        c.finish(38)
        val report=c.summary()
        for (v in listOf("first 20ms","service error at 31ms","frame 25ms","processed 28ms",
            "mentions history","term unsupported","38ms · ended","invalid input receipt"))
            assertTrue(report,report.contains(v))
        assertFalse(report.contains("private",ignoreCase=true))
    }
    @Test fun memoryWithoutDetailedLogKeepsErrorTags() {
        val c=ContextLog(false,true)
        c.event(4,"FIELD_STATE_SNAPSHOT"); c.event(9,"ISSUE_UNKNOWN")
        assertTrue(c.summary().contains("mentions state_snapshot · term unknown"))
        assertFalse(c.summary().contains("First eligible"))
    }
    @Test fun scopedOffers() {
        val m=load().begin()
        val session=SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,false,m).getJSONObject("session")
        assertEquals(0,session.getJSONObject("state_snapshot").getInt("revision"))
        assertEquals(1,session.getJSONObject("history").getInt("number"))
        assertFalse(session.getJSONObject("history").getBoolean("resume"))
        assertFalse(SkydiveSignaling.offer("s").getJSONObject("session").has("history"))
        assertThrows(IllegalArgumentException::class.java) {
            SkydiveSignaling.offer("s",SkydiveSignaling.Platform.MACOS_EVALUATION,true,true,m)
        }
    }
    @Test fun snapshotRoundTrip() {
        val state=load()
        val h=state.begin().getJSONObject("history")
        val r=state.process(message())
        assertEquals("committed",r.getString("outcome"))
        assertEquals(1,r.getInt("revision"))
        val m=load().begin()
        assertNotEquals(h.getString("id"),m.getJSONObject("history").getString("id"))
        assertEquals(2,m.getJSONObject("history").getInt("number"))
        val s=m.getJSONObject("state_snapshot")
        assertEquals("u0",s.getString("last_update_id"))
        assertEquals("opaque",s.getJSONArray("files").getJSONObject(0).getString("ciphertext"))
        assertEquals(1,s.getJSONArray("tasks").length())
    }
    @Test fun failedWriteHasNoPositiveReceipt() {
        val s=load();fail=true
        assertEquals("rejected",s.process(message()).getString("outcome"))
        assertEquals(0L,s.revision);assertEquals(0L,load().revision)
        fail=false
        assertEquals("committed",s.process(message()).getString("outcome"))
    }
    @Test fun retriesAndConflicts() {
        val s=load()
        s.process(message());val retry=load()
        assertEquals("committed",retry.process(message()).getString("outcome"))
        val other=message().apply{getJSONObject("update").put("next_task_id",3)}
        assertEquals("revision_conflict",retry.process(other).getString("reason"))
        assertEquals("revision_conflict",retry.process(message(2)).getString("reason"))
        assertEquals(1,writes)
    }
    @Test fun stagedChunks() {
        val raw=message().getJSONObject("update").toString()
        val s=load()
        assertTrue(s.process(chunk(0,raw.take(17))).getBoolean("partial"))
        assertTrue(s.incomplete);assertEquals(0,writes)
        assertEquals("committed",s.process(chunk(1,raw.drop(17))).getString("outcome"))
        assertFalse(s.incomplete);assertEquals(1,writes)
    }
    @Test fun interleavedOrMalformedTransfersFail() {
        val s=load()
        assertThrows(Exception::class.java){s.process(chunk(1,"x"))}
        assertThrows(Exception::class.java){s.process(message().put("chunk",JSONObject()))}
        s.process(chunk(0,"x"))
        assertThrows(Exception::class.java){s.process(chunk(1,"y","other"))}
        assertThrows(Exception::class.java){s.process(message())}
        assertEquals(0,writes)
    }
    @Test fun staleFilesAndDanglingReferencesFailClosed() {
        val s=load()
        s.process(message())
        for(m in listOf(
            message(1).apply { getJSONObject("update").getJSONArray("upsert_files").getJSONObject(0).put("revision",1) },
            message(1).apply { getJSONObject("update").getJSONArray("upsert_files").getJSONObject(0).put("owner_task_id",3) },
            message(1).apply { getJSONObject("update").put("extra",42) },
            message(1).apply { getJSONObject("update").put("upsert_items",JSONArray("""[{"id":"test","revision":1,"kind":"user_text","attachments":[{}]}]""")) }
        )) assertEquals("rejected",s.process(m).getString("outcome"))
        assertEquals(1,writes)
    }
    @Test fun contextMarkersSurviveNoiseWithoutRawLabels() {
        val c=ContextLog(true,true)
        c.event(0,"CREATED");c.event(1,"OFFER",1);c.event(2,"RESTORED",1)
        c.event(5,"secret");c.event(6,"STOP_COMMAND");c.frame(10);c.event(15,"MARK")
        repeat(80){c.event(20L+it,"INPUT")}
        val log=c.summary()
        assertTrue(log.contains("frame age 5ms"));assertFalse(log.contains("secret"));assertTrue(log.contains("matched r1"))
        assertTrue(log.lines().size<40)
        val report=SessionReport(1000L,"20 min","Test stop",contextLog=log)
        assertEquals(report,SessionReport.decode(SessionReport.encode(listOf(report))).single())
        assertTrue(report.details().contains("Lost context"))
    }
    @Test fun traceMeasuresProtocolActivityOnly() {
        val log=ContextLog(true,false)
        log.event(3,"RX",1); log.event(4,"RX",4); log.event(5,"RX",4)
        log.event(6,"STOP_COMMAND"); log.frame(7); log.event(8,"FRAME_TICK"); log.frame(9)
        log.event(10,"MARK"); log.event(11,"FRAME_INVALID",3)
        val summary=log.summary()
        assertTrue(summary.contains("command batches 2 · computer.stop 1"))
        assertFalse(summary.contains("turns"))
        assertTrue(summary.contains("Eligible frames 2 · ID collisions prevented 1"))
        assertTrue(summary.contains("duplicate ID"))
    }
    @Test fun timingAndOptOut() {
        val c=ContextLog(true,false)
        c.event(100,"CHECK");c.event(157,"SAFETY_CANCELLED")
        assertTrue(c.summary().contains("57ms"))
        val silent=ContextLog(false,false);silent.event(1,"CREATED");assertEquals("",silent.summary())
    }
    private fun opaque(kind:String) = JSONObject().put("id","abc").put("kind",kind)
        .put("task_ids",JSONArray().put(1)).put("created",1800000000)
        .put("revision",1).put("expires_at",3000000000L).put("ciphertext","opaque-example")
    private fun withItems(items:JSONArray) = message().apply {getJSONObject("update").put("upsert_items",items)}

    @Test fun sealedHistorySurvivesReopenWithoutAttachments() {
        val s=load()
        s.begin()
        val rows=JSONArray()
        listOf("system_prompt","reasoning","observation","image_header").forEachIndexed { i,k ->
            rows.put(opaque(k).put("id","i$i").put("text",JSONObject.NULL)
                .put("attachments",if(i%2==0) JSONObject.NULL else JSONArray()))
        }
        val result=s.process(withItems(rows))
        assertEquals("committed",result.getString("outcome"))
        assertNull(s.failure)
        assertEquals(1,result.getInt("revision"))
        val snapshot=load().begin().getJSONObject("state_snapshot")
        assertEquals(1,snapshot.getInt("revision"))
        val saved=snapshot.getJSONArray("items")
        assertEquals(rows.length(),saved.length())
        for (i in 0 until rows.length()) {
            val original=rows.getJSONObject(i)
            val copy=saved.getJSONObject(i)
            for (key in listOf("id","kind","ciphertext","revision","expires_at","task_ids","attachments"))
                assertEquals(original.get(key).toString(),copy.get(key).toString())
        }
    }
    @Test fun failClosedWithLocalReasons() {
        val s=load()
        val item=opaque("observation")
        for((row,expected) in listOf(
            opaque("secret-kind") to MemoryIssue.KIND,
            opaque("system_prompt").put("text","secret") to MemoryIssue.OPAQUE,
            opaque("reasoning").put("ciphertext","") to MemoryIssue.OPAQUE,
            opaque("image_header").put("secret-key",true) to MemoryIssue.SHAPE,
            opaque("image_header").put("attachments",JSONArray().put(JSONObject())) to MemoryIssue.ATTACHMENT,
            opaque("observation").put("expires_at",0) to MemoryIssue.EXPIRED,
            opaque("observation").put("expires_at","invalid") to MemoryIssue.EXPIRY,
            opaque("observation").put("revision",0) to MemoryIssue.ZERO_ITEM
        )) {
            val result=s.process(withItems(JSONArray().put(row)))
            assertEquals("storage_failure",result.getString("reason"))
            assertEquals(4,result.length())
            assertEquals(0L,s.revision)
            assertEquals(0,writes)
            assertEquals(expected,s.failure!!.issue)
            val log=ContextLog(false,true)
            log.memoryFailure(s.failure!!)
            assertTrue(log.summary().contains("1/1/1 tasks/files/items"))
            assertFalse(log.summary().contains("secret"))
            assertFalse(log.summary().contains("opaque-example"))
            val silent=ContextLog(false,false)
            silent.memoryFailure(s.failure!!)
            assertEquals("",silent.summary())
        }
        assertEquals("committed",s.process(withItems(JSONArray().put(item))).getString("outcome"))
        assertNull(s.failure)
    }
    @Test fun storageStepsAndSizeAreDistinct() {
        for (issue in MemoryIssue.entries.filter { it.storage }) {
            val s=MemoryState(MemoryState.empty()) { throw VaultFailure(issue) }
            assertEquals("rejected",s.process(message()).getString("outcome"))
            assertEquals(issue,s.failure!!.issue)
            assertEquals(0L,s.revision)
        }
        val s=load()
        val huge=opaque("observation").put("ciphertext","x".repeat(MemoryState.MAX))
        assertEquals("rejected",s.process(withItems(JSONArray().put(huge))).getString("outcome"))
        assertEquals(MemoryIssue.SIZE,s.failure!!.issue)
        assertEquals(0,writes)
        fail=true
        s.process(message())
        assertEquals(MemoryIssue.WRITE,s.failure!!.issue)
        assertEquals("revision_conflict",s.process(message(2)).getString("reason"))
        assertNull(s.failure)
    }
    @Test fun taskAndFileIssuesAreDistinct() {
        val s=load()
        for((field,expected) in listOf("source" to MemoryIssue.SOURCE,"state" to MemoryIssue.STATE,
            "title" to MemoryIssue.TASK_TEXT,"revision" to MemoryIssue.ZERO_FILE,"owner_task_id" to MemoryIssue.OWNER)) {
            val msg=message()
            val table=if(field=="revision" || field=="owner_task_id") "upsert_files" else "upsert_tasks"
            msg.getJSONObject("update").getJSONArray(table).getJSONObject(0).put(field,0)
            assertEquals("rejected",s.process(msg).getString("outcome"))
            assertEquals(expected,s.failure!!.issue)
        }
        assertEquals(0,writes)
    }
}
