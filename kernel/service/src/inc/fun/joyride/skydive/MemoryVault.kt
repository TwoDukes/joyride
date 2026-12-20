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
    private var writer=0L
    fun prefs(c:Context)=c.getSharedPreferences("task_memory",Context.MODE_PRIVATE)
    fun enabled(c:Context)=prefs(c).getBoolean("enabled",false)
    private fun file(c:Context)=AtomicFile(File(c.noBackupFilesDir,"task-state.bin"))
    private fun tail(c:Context)=AtomicFile(File(c.noBackupFilesDir,"task-edits.bin"))
    private fun alias(epoch:String)="joyride.tasks."+epoch
    private fun keys()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}

    @Synchronized fun erase(c:Context) {
        writer++
        val p=prefs(c)
        val old=p.getString("epoch",null)
        check(p.edit().clear().commit())
        file(c).delete()
        tail(c).delete()
        if(old!=null) runCatching { keys().deleteEntry(alias(old)) }
    }
    @Synchronized fun open(c:Context): MemoryState {
        check(enabled(c))
        val p=prefs(c)
        val epoch=p.getString("epoch",null) ?: UUID.randomUUID().toString().also {
            check(p.edit().putString("epoch",it).commit())
        }
        val target=file(c)
        val key=keys().getKey(alias(epoch),null) ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias(epoch),PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM).setEncryptionPaddings(ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        val pending=tail(c)
        fun read(source:AtomicFile,limit:Int):JSONObject {
            require(source.baseFile.length() in 28L..(limit+28L))
            return JSONObject(String(MemoryCipher.open(source.readFully(),key),Charsets.UTF_8))
        }
        val root=if(!target.baseFile.exists()) {
            check(!pending.baseFile.exists())
            MemoryState.empty()
        } else read(target,MemoryState.MAX)
        val ticket=++writer
        fun store(dest:AtomicFile, state:JSONObject, revision:Long, tasks:Int, files:Int, usage:MemoryUsage) {
            synchronized(this) {
                guarded(MemoryIssue.WRITER) {
                    check(ticket==writer && p.getString("epoch",null)==epoch && enabled(c))
                }
                val data=guarded(MemoryIssue.SEAL) {
                    val plain=state.toString().toByteArray()
                    if(dest===pending) check(plain.size<=MemoryJournal.BYTES)
                    MemoryCipher.seal(plain,key)
                }
                guarded(MemoryIssue.WRITE) {
                    val out=dest.startWrite()
                    try {
                        out.write(data)
                        out.fd.sync()
                        dest.finishWrite(out)
                    } catch(e:Exception) {dest.failWrite(out);throw e}
                }
                guarded(MemoryIssue.VERIFY) { check(dest.readFully().contentEquals(data)) }
                // Only discard the journal once the checkpoint is durable.
                if(dest===target) pending.delete()
                guarded(MemoryIssue.INDEX) {
                    p.edit().putLong("revision",revision).putInt("tasks",tasks).putInt("files",files)
                        // UI hint only. The encrypted state is authoritative on each open.
                        .putBoolean("checkpoint",dest===pending || state.has("activity"))
                        .putInt("items",usage.items).putInt("bytes",usage.bytes).apply()
                }
            }
        }
        val journal=MemoryJournal { tail,usage,tasks,files ->
            store(pending,tail,tail.getLong("base")+tail.getJSONArray("edits").length(),tasks,files,usage)
        }
        val state=MemoryState(root,journal) { record ->
            val s=record.getJSONObject("snapshot")
            store(target,record,s.getLong("revision"),s.getJSONArray("tasks").length(),
                s.getJSONArray("files").length(),MemoryUsage(record.toString().toByteArray().size,
                    s.getJSONArray("items").length()))
        }
        if(pending.baseFile.exists()) state.recover(read(pending,MemoryJournal.BYTES))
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
