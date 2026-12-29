package inc.`fun`.joyride.skydive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Encrypted checkpoint and bounded journal for one login. Refresh preserves the login namespace.
 * New interactive sign-in, explicit erase and sign-out invalidate any old writer. */
internal object MemoryVault {
    private inline fun <T> guarded(issue:MemoryIssue, operation:()->T):T =
        try { operation() } catch (_:Exception) { throw VaultFailure(issue) }
    @Volatile private var writer=0L
    private fun pageDir(c:Context,epoch:String)=File(c.noBackupFilesDir,"history-"+UUID.fromString(epoch))
    fun budget(c:Context)=StorageBudget.bytes(prefs(c).getInt(StorageBudget.KEY,StorageBudget.DEFAULT))
    fun prefs(c:Context)=c.getSharedPreferences("task_memory",Context.MODE_PRIVATE)
    fun include(enabled:Boolean,voice:Boolean,fastest:Boolean,probe:Int,fresh:Boolean) =
        enabled && voice && !fastest && probe==0 && !fresh
    fun enabled(c:Context)=prefs(c).getBoolean("enabled",false)
    private fun file(c:Context)=AtomicFile(File(c.noBackupFilesDir,"task-state.bin"))
    private fun tails(c:Context)=List(MemoryJournal.PAGES) { i ->
        AtomicFile(File(c.noBackupFilesDir,if(i==0) "task-edits.bin" else "task-edits-$i.bin"))
    }
    private fun alias(epoch:String)="joyride.tasks."+epoch
    private fun keys()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}

    @Synchronized fun erase(c:Context) {
        writer++
        val p=prefs(c)
        val old=p.getString("epoch",null)
        check(p.edit().clear().commit())
        file(c).delete()
        tails(c).forEach { it.delete() }
        if(old!=null) {
            runCatching { keys().deleteEntry(alias(old)) }
            val retired=pageDir(c,old)
            // Invalidate the key and writer before unlinking potentially thousands of files.
            if(retired.exists()) kotlin.concurrent.thread(name="Joyride-memory-erase",isDaemon=true) {
                retired.deleteRecursively()
            }
        }
    }
    @Synchronized fun open(c:Context, readOnly:Boolean=false): MemoryState {
        check(enabled(c))
        val p=prefs(c)
        val prior=p.getString("epoch",null)
        if(readOnly) check(prior!=null && file(c).baseFile.exists())
        val epoch=prior ?: UUID.randomUUID().toString().also {
            check(p.edit().putString("epoch",it).commit())
        }
        val target=file(c)
        val previousKey=keys().getKey(alias(epoch),null)
        if(readOnly || target.baseFile.exists()) check(previousKey!=null)
        val key=previousKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias(epoch),PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM).setEncryptionPaddings(ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        val pending=tails(c)
        fun read(source:AtomicFile,limit:Int):JSONObject {
            require(source.baseFile.length() in 28L..(limit+28L))
            return JSONObject(String(MemoryCipher.open(source.readFully(),key),Charsets.UTF_8))
        }
        val disk=if(!target.baseFile.exists()) {
            check(pending.none { it.baseFile.exists() })
            MemoryState.empty()
        } else read(target,MemoryState.MAX)
        val ticket=if(readOnly) writer else ++writer
        val files=PageFiles(pageDir(c,epoch),key,budget(c)) { !readOnly && ticket==writer }
        val root=MemoryState.unpack(disk)
        fun store(dest:AtomicFile, state:JSONObject, revision:Long, tasks:Int, files:Int, usage:MemoryUsage?) {
            synchronized(this) {
                guarded(MemoryIssue.WRITER) {
                    check(!readOnly && ticket==writer && p.getString("epoch",null)==epoch && enabled(c))
                }
                val plain=guarded(MemoryIssue.FORMAT) { state.toString().toByteArray() }
                val counts=usage ?: MemoryUsage(plain.size,state.getJSONObject("snapshot").getJSONArray("items").length())
                // Keep only counts in preferences. A full checkpoint has no journal statistics.
                val startup=if (dest!==target) counts.startup else if (state.has("format"))
                    state.getJSONObject("record").toString().toByteArray().size
                else {
                    val s=state.getJSONObject("snapshot")
                    val header=JSONObject()
                    state.keys().forEach { if(it!="snapshot") header.put(it,state.get(it)) }
                    val meta=JSONObject()
                    s.keys().forEach { meta.put(it,if(it=="items") org.json.JSONArray() else s.get(it)) }
                    header.put("snapshot",meta).toString().toByteArray().size
                }
                val data=guarded(MemoryIssue.SEAL) {
                    if(dest!==target) check(plain.size<=MemoryJournal.BYTES)
                    MemoryCipher.seal(plain,key)
                }
                guarded(MemoryIssue.WRITE) {
                    if (dest===target && state.has("format")) {
                        val dir=pageDir(c,epoch)
                        if (dir.exists()) {
                            val fd=android.system.Os.open(dir.path,android.system.OsConstants.O_RDONLY,0)
                            try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
                        }
                    }
                    val out=dest.startWrite()
                    try {
                        out.write(data)
                        out.fd.sync()
                        dest.finishWrite(out)
                    } catch(e:Exception) {dest.failWrite(out);throw e}
                }
                guarded(MemoryIssue.VERIFY) { check(dest.readFully().contentEquals(data)) }
                // Only discard the journal once the checkpoint is durable.
                if(dest===target) guarded(MemoryIssue.WRITE) {
                    // Remove highest page first so even interrupted cleanup leaves a prefix.
                    pending.asReversed().forEach { it.delete(); check(!it.baseFile.exists()) }
                }
                guarded(MemoryIssue.INDEX) {
                    p.edit().putLong("revision",revision).putInt("tasks",tasks).putInt("files",files)
                        // UI hint only. The encrypted state is authoritative on each open.
                        .putBoolean("checkpoint",dest!==target || state.has("activity") || state.optJSONObject("record")?.has("activity")==true)
                        .putInt("startup_bytes",startup).putInt("items",counts.items).putInt("bytes",counts.bytes).apply()
                }
            }
        }
        val journal=MemoryJournal(MemoryJournal.PAGES) { tail,usage,tasks,files ->
            store(pending[tail.getInt("page")],tail,tail.getLong("base")+tail.getJSONArray("edits").length(),tasks,files,usage)
        }
        val state=MemoryState(root,journal,files) { record ->
            val paged=record.has("format")
            val raw=if(paged) record.getJSONObject("record") else record
            val s=raw.getJSONObject("snapshot")
            val counts=if(paged) MemoryUsage(record.getInt("bytes"),record.getInt("items")) else null
            store(target,record,s.getLong("revision"),s.getJSONArray("tasks").length(),
                s.getJSONArray("files").length(),counts)
        }
        if(disk.has("format")) check(state.usage.bytes==disk.getInt("bytes") && state.usage.items==disk.getInt("items"))
        state.recoverPages(pending.map { if(it.baseFile.exists()) read(it,MemoryJournal.BYTES) else null })
        check(state.revision>=p.getLong("revision",0))
        return state
    }
}

internal object MemoryCipher {
    fun open(bytes:ByteArray,key:java.security.Key):ByteArray {
        require(bytes.size in 28..(MemoryState.MAX+28))
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes.copyOf(12)))
        return cipher.doFinal(bytes,12,bytes.size-12)
    }
    fun seal(plain:ByteArray,key:java.security.Key):ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        check(plain.size<=MemoryState.MAX && cipher.iv.size==12)
        return cipher.iv+cipher.doFinal(plain)
    }
}
