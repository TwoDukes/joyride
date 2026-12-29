package inc.`fun`.joyride.skydive

import android.content.*
import android.media.projection.MediaProjection
import android.os.*
import android.util.Log
import inc.`fun`.joyride.ChatLogin
import kotlinx.coroutines.*
import org.webrtc.audio.JavaAudioDeviceModule
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal open class PeerEvents : Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: IceGatheringState) {
        if (state == IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class Description : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException()) }
    override fun onSetFailure(message: String) = onCreateFailure(message)
    suspend fun await() = withTimeout(10_000) { result.await() }
}

internal class SkydivePeer(private val owner: SkydiveForeground, private val task: String,
    private val permission: Intent, private var size: Pair<Int, Int>, private val fresh: Boolean,
    private val note: Boolean) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Skydive-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val login = ChatLogin(owner)
    private val voice = task.isEmpty()
    private val ink = true
    @Volatile private var answerModel = ""
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    @Volatile private var channel: DataChannel? = null
    @Volatile private var exchange: SkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var live = false
    private val calls = SkydiveCalls(owner, ::send, ::activate, { outcome ->
        when (outcome) {
            SkydiveCalls.Outcome.PROBE_CREATED, SkydiveCalls.Outcome.FINISHED, SkydiveCalls.Outcome.HANGUP,
            SkydiveCalls.Outcome.SERVER_CLOSED, SkydiveCalls.Outcome.STOP_COMMAND ->
                finish(null, cause = outcome.label)
            SkydiveCalls.Outcome.ACCESS_DENIED -> finish(outcome.label, denied = true)
            else -> finish(outcome.label)
        }
    }, owner::dispatch)
    private fun finish(reason: String?, denied: Boolean = false, cause: String? = null) {
        // The protocol callback already runs on main. Preserve its order relative
        // to later transport teardown rather than queuing a second callback.
        val notify = Runnable { if (!closed) owner.end(reason, accessDenied = denied, cause = cause) }
        if (Looper.myLooper() === Looper.getMainLooper()) notify.run() else main.post(notify)
    }
    private fun send(text: String) {
        if (closed) return
        scope.launch {
            if (!closed && channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)) != true)
                finish("Data channel send failed")
        }
    }

    // A gzip request authorizes the frozen archive once, starting at zero.
    // Text requests select a single page. Build at most one page at a time.
    private fun bindPages(archive:HistoryArchive) {
        val pending=java.util.concurrent.atomic.AtomicInteger()
        val output=kotlinx.coroutines.sync.Mutex()
        var binaryStarted=false // read and written only on the protocol queue
        calls.pageSender=enqueue@{ index,binary ->
            if(closed || binaryStarted || index !in 0 until archive.count) return@enqueue false
            if(binary && (index!=0 || pending.get()!=0)) return@enqueue false
            if(pending.incrementAndGet()>2) { pending.decrementAndGet(); return@enqueue false }
            if(binary) binaryStarted=true
            scope.launch {
                output.lock()
                try {
                    val until=if(binary) archive.count else index+1
                    val transferMs=(25_000L+archive.count*180L).coerceAtMost(300_000L)
                    withTimeout(if(binary) transferMs else 4000L) {
                        for (page in index until until) {
                            if (closed) return@withTimeout
                            val parts=withContext(Dispatchers.IO) {
                                if(binary) archive.binaryFrames(page) else archive.envelopes(page)
                            }
                            for (bytes in parts) {
                                if(closed) return@withTimeout
                                val pipe=checkNotNull(channel)
                                while(!closed && pipe.bufferedAmount()>256*1024) delay(12)
                                if(closed) return@withTimeout
                                check(pipe.send(DataChannel.Buffer(ByteBuffer.wrap(bytes),binary)))
                            }
                        }
                        if(binary && !closed) {
                            // Local drain is observable. Server acceptance is not.
                            val pipe=checkNotNull(channel)
                            while(!closed && pipe.bufferedAmount()>0L) delay(15)
                            if(!closed) calls.post("historyDrained")
                        }
                    }
                } catch (_:TimeoutCancellationException) {
                    if (!closed) finish("History transport timed out")
                } catch (_:Exception) {
                    if (!closed) finish("History page send failed")
                } finally {
                    output.unlock()
                    pending.decrementAndGet()
                }
            }
            true
        }
    }

    fun interrupt() = calls.post("interrupt")

    private val events = object : PeerEvents() {
        override fun onConnectionChange(state: PeerConnectionState) {
            when (state) {
                PeerConnectionState.FAILED -> finish("WebRTC connection failed")
                PeerConnectionState.CLOSED -> finish("WebRTC connection closed")
                PeerConnectionState.DISCONNECTED, PeerConnectionState.CONNECTED -> {
                    val up = state == PeerConnectionState.CONNECTED
                    if (!live) {
                        if (!up) finish("Connection lost")
                        return
                    }
                    main.post {
                        if (!closed) {
                            // Retire the old input generation before accepting a recovered frame.
                            owner.linkChanged(up)
                            calls.post("link", if (up) "connected" else "disconnected")
                        }
                    }
                }
                else -> Unit
            }
        }
    }
    private val listener = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            scope.launch { if (!closed && channel?.state() == DataChannel.State.CLOSED) finish("Data channel closed") }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 65536) return finish("Invalid message")
            val data = Charsets.UTF_8.decode(buffer.data).toString()
            calls.post("event", data)
        }
    }

    fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = SkydiveVideo(context, { owner.generation }, { epoch, stamp, w, h ->
                    if (live && !closed) main.post {
                        if (!closed && owner.frame(epoch, w, h)) calls.post("frame", JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish("Video encoding failed") }, {})
                stage = "H.264"
                check(encoder.supportedCodecs.isNotEmpty())
                val builder = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) JavaAudioDeviceModule.builder(owner.applicationContext).createAudioDeviceModule() else null
                val f = try {
                    if (device != null) builder.setAudioDeviceModule(device)
                    builder.createPeerConnectionFactory()
                } finally {
                    device?.release()
                }
                factory = f
                val peer = checkNotNull(f.createPeerConnection(RTCConfiguration(emptyList()).apply {
                    sdpSemantics = SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = TcpCandidatePolicy.DISABLED
                }, events))
                pc = peer
                peer.setAudioPlayout(false)
                peer.setAudioRecording(false)
                if (voice) {
                    val source = f.createAudioSource(MediaConstraints()).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { setEnabled(false) }
                    peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(SEND_RECV))
                } else peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(SEND_ONLY))
                val source = f.createVideoSource(true).also { video = it }
                source.adaptOutputFormat(size.first, size.second, SkydiveVideo.MAX_FPS)
                track = f.createVideoTrack("screen", source)
                val sender = peer.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(SEND_ONLY)).sender
                SkydiveVideo.configure(sender)
                channel = peer.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
                channel!!.registerObserver(listener)
                stage = "Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                withTimeout(5000) { events.gathered.await() }
                val sdp = peer.localDescription.description
                check(sdp.contains("H264/"))
                if (closed) return@launch
                stage = "Sign-in or signaling"
                val useMemory = MemoryVault.enabled(owner) && voice && !fresh
                check(!note || useMemory)
                var archive: HistoryArchive? = null
                val memory = if (useMemory) {
                    stage = "Opening saved memory"
                    withContext(Dispatchers.IO) {
                        val state = MemoryVault.open(owner).also { calls.memory = it }
                        state.begin(autoPage=true) { archive = it }
                    }
                } else null
                if (!closed) archive?.let { bindPages(it) }
                if (closed) return@launch
                val expected = memory?.let {
                    JSONObject(it.getJSONObject("history").toString())
                        .put("revision", it.getJSONObject("state_snapshot").getLong("revision"))
                }
                if (expected != null) main.post { calls.memory?.let { owner.memoryUsage(it.usage) } }
                stage = if (useMemory) "Restoring memory" else "Connecting"
                val answer = withContext(Dispatchers.IO) {
                    var refresh = false
                    val signal = SkydiveSignaling({ login.access(refresh) }, SystemClock::elapsedRealtime,
                        owner.handshake, Dispatchers.IO.asExecutor()).also { exchange = it }
                    if (closed) error("Stopped")
                    try { signal.answer(sdp, ink, false, memory) }
                    catch (e: SkydiveSignaling.Status) {
                        if (e.code != 401 || closed) throw e
                        refresh = true
                        signal.answer(sdp, ink, false, memory)
                    }
                }
                if (closed) return@launch
                stage = "Answer"
                answerModel = answer.reportedModel()
                val settings = owner.getSharedPreferences("controls", Context.MODE_PRIVATE)
                val inset = settings.getBoolean("inset_scroll", false)
                calls.post("start", JSONObject().put("id", answer.id()).put("task", task)
                    .put("pairTaps",voice && settings.getBoolean("pair_taps",true))
                    .put("ink", ink).put("inset", inset).put("memory", expected)
                    .put("newCallNote",SessionNote.message(note,expected?.getLong("revision")))
                    .put("pageCount",archive?.count ?: 0))
                Description().also { peer.setRemoteDescription(it,
                    SessionDescription(SessionDescription.Type.ANSWER, answer.sdp())) }.await()
            } catch (e: PageFailure) {
                finish("Paging unavailable · "+e.issue.label)
            } catch (e: SkydiveSignaling.Status) {
                finish("Skydive HTTP ${e.code} ${e.category}", e.accessDenied())
            } catch (e: Exception) {
                Log.w("Joyride", "$stage failed: " + e.javaClass.simpleName)
                finish("$stage failed")
            }
        }
    }

    // Serialize with activation and shutdown. Resize the existing projection
    // rather than consuming the single-use screen sharing grant again.
    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
                capture?.changeCaptureFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
            } catch (_: Exception) { finish("Screen resize failed") }
        }
    }

    private fun activate(createdModel: String) {
        if (closed) return
        val verdict = ModelSpeed.assess(false, answerModel, createdModel)
        if (!verdict.accept) return finish(verdict.label)
        if (!owner.modelReady()) return
        scope.launch {
            try {
                if (closed) return@launch
                val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                    override fun onStop() = finish(null, cause = "Android ended screen sharing")
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed) owner.observe() }
                    }
                })
                val helper = SurfaceTextureHelper.create("Skydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video!!.capturerObserver
                capturer.initialize(helper, owner, object : CapturerObserver by sink {
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (live && !closed && owner.generation >= 0) sink.onFrameCaptured(frame)
                    }
                })
                capture = capturer
                live = true
                capturer.startCapture(size.first, size.second, SkydiveVideo.MAX_FPS)
                if (voice && !closed) {
                    pc!!.setAudioRecording(true)
                    mic!!.setEnabled(true)
                }
                main.post { if (!closed) owner.connected(voice) }
            } catch (_: Exception) { finish("Screen capture failed") }
        }
    }

    override fun close() {
        closed = true
        live = false
        exchange?.close()
        calls.close()
        scope.launch {
            mic?.setEnabled(false)
            pc?.setAudioRecording(false)
            runCatching { capture?.stopCapture() }
            capture?.dispose()
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
            pc?.dispose()
            track?.dispose()
            mic?.dispose()
            audio?.dispose()
            video?.dispose()
            texture?.dispose()
            factory?.dispose()
            egl?.release()
            worker.close()
        }
    }

    companion object {
        private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
    }
}
