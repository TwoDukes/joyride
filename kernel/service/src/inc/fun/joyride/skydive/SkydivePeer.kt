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
    private val permission: Intent, private var size: Pair<Int, Int>, private val fastest: Boolean, private val probe:Int = 0,
    private val resumeHistory:Boolean = false) : AutoCloseable {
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
            SkydiveCalls.Outcome.ACCESS_DENIED -> finish(outcome.label, denied = !fastest)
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
                        if (!closed && owner.frame(epoch, stamp, w, h)) calls.post("frame", JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish("Video encoding failed") }, {
                    if (live && !closed) main.post { if(!closed) owner.event("FRAME_TICK") }
                })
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
                val useMemory = probe == 0 && voice && !fastest && MemoryVault.enabled(owner)
                check(!resumeHistory || useMemory)
                val memory = if (probe != 0) SkydiveSignaling.testFields(probe) else if (useMemory) {
                    stage = if(resumeHistory) "Local checkpoint preparation" else "Opening task memory"
                    withContext(Dispatchers.IO) {
                        MemoryVault.open(owner).also { calls.memory = it }.begin(resume=resumeHistory)
                    }
                } else null
                if (closed) return@launch
                val expected = if (!useMemory && probe != 4) null else requireNotNull(memory).let {
                    val h = it.getJSONObject("history")
                    val state=it.getJSONObject(if(resumeHistory) "state_checkpoint" else "state_snapshot")
                    JSONObject(h.toString()).put("revision",state.getLong("revision"))
                }
                if (expected != null) main.post {
                    calls.memory?.let { owner.memoryUsage(it.usage) }
                    owner.event(if(probe == 4) "TEST_OFFER" else if(resumeHistory) "CHECKPOINT_OFFER" else "OFFER",expected.getLong("revision"))
                }
                stage = if (resumeHistory) "Checkpoint handshake" else if (useMemory) "Memory handshake" else "WebRTC"
                val answer = withContext(Dispatchers.IO) {
                    var refresh = false
                    val signal = SkydiveSignaling({ login.access(refresh) }, SystemClock::elapsedRealtime,
                        owner.handshake, Dispatchers.IO.asExecutor()).also { exchange = it }
                    if (closed) error("Stopped")
                    try { signal.answer(sdp, ink, fastest, memory) }
                    catch (e: SkydiveSignaling.Status) {
                        if (e.code != 401 || closed) throw e
                        refresh = true
                        signal.answer(sdp, ink, fastest, memory)
                    }
                }
                if (closed) return@launch
                stage = "Answer"
                main.post { if(!closed) owner.event("ANSWER") }
                answerModel = answer.reportedModel()
                val inset = owner.getSharedPreferences("gesture_diag", Context.MODE_PRIVATE)
                    .getBoolean("inset_scroll", false)
                calls.post("start", JSONObject().put("id", answer.id()).put("task", task)
                    .put("ink", ink).put("inset", inset).put("memory", expected).put("probe",probe != 0))
                Description().also { peer.setRemoteDescription(it,
                    SessionDescription(SessionDescription.Type.ANSWER, answer.sdp())) }.await()
            } catch (e: SkydiveSignaling.Status) {
                // A refusal for an experimental model says nothing about normal access.
                finish("Skydive HTTP ${e.code} ${e.category}", !fastest && e.accessDenied())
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
        if (probe != 0) return finish("Startup test stopped before capture")
        // Both the SDP answer and the matching session.created may omit the model.
        // Refuse an unverified Fastest request before starting screen capture or the mic.
        val verdict = ModelSpeed.assess(fastest, answerModel, createdModel)
        if (!verdict.accept) return finish(verdict.label)
        if (!owner.modelReady(verdict.label)) return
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
