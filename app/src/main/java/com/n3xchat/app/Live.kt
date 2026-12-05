package com.n3xchat.app

import android.content.Context
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * v0.4 Kik Live: the WebRTC engine.
 *
 * Topology: small-scale MESH. The host holds one PeerConnection per
 * viewer (hard cap 8 viewers, enforced by the backend listing) and sends
 * its camera + mic to each of them; viewers hold a single PeerConnection
 * to the host and receive only. There is no SFU/broadcast server: the
 * host phone's upload bandwidth pays for every viewer, which is why the
 * cap exists. Media is encrypted in transit by WebRTC's built-in DTLS /
 * SRTP, but a mesh stream is NOT end-to-end encrypted the way N3xChat
 * 1:1 chats are - the app and docs say so plainly.
 *
 * Signaling (SDP + ICE) does not happen here: this class raises callbacks
 * and the Live screens carry the payloads over the relay envelope system
 * (Sync.sendLivePayload / LiveBus). STUN only (Google's public STUN
 * server); there is no TURN server, so some strict NATs and carrier
 * networks will fail to connect - again, documented, not hidden.
 */
class LiveEngine(
    context: Context,
    private val onLocalDescription: (peerHash: String, type: String, sdp: String) -> Unit,
    private val onLocalIce: (peerHash: String, candidate: IceCandidate) -> Unit,
    private val onRemoteVideo: (peerHash: String, track: VideoTrack) -> Unit,
    private val onIceState: (peerHash: String, state: PeerConnection.IceConnectionState) -> Unit,
) {
    private val appContext = context.applicationContext

    val eglBase: EglBase = EglBase.create()

    private var factory: PeerConnectionFactory? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var capturer: VideoCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null

    var localVideoTrack: VideoTrack? = null
        private set
    var localAudioTrack: AudioTrack? = null
        private set

    private val peers = mutableMapOf<String, PeerConnection>()
    private val remoteDescSet = mutableSetOf<String>()
    private val pendingIce = mutableMapOf<String, MutableList<IceCandidate>>()

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        val created = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .createPeerConnectionFactory()
        factory = created
        return created
    }

    /** Starts the camera (front by default) + mic and builds local tracks.
     *  Host only - viewers never capture. Returns false if no camera. */
    fun startCapture(frontCamera: Boolean = true): Boolean {
        val f = ensureFactory()
        val enumerator = Camera2Enumerator(appContext)
        val names = enumerator.deviceNames
        val chosen = names.firstOrNull { name ->
            if (frontCamera) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
        } ?: names.firstOrNull() ?: return false
        val cap = enumerator.createCapturer(chosen, null) ?: return false
        capturer = cap
        val helper = SurfaceTextureHelper.create("N3xLiveCapture", eglBase.eglBaseContext)
        surfaceHelper = helper
        val vs = f.createVideoSource(false)
        videoSource = vs
        cap.initialize(helper, appContext, vs.capturerObserver)
        cap.startCapture(1280, 720, 30)
        localVideoTrack = f.createVideoTrack("n3xlive-video", vs)
        val asrc = f.createAudioSource(MediaConstraints())
        audioSource = asrc
        localAudioTrack = f.createAudioTrack("n3xlive-audio", asrc)
        return true
    }

    fun switchCamera() {
        val cap = capturer as? CameraVideoCapturer ?: return
        cap.switchCamera(null)
    }

    private fun iceConfig(): PeerConnection.RTCConfiguration {
        val stun = PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        val config = PeerConnection.RTCConfiguration(listOf(stun))
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        return config
    }

    /** Creates (or returns) the PeerConnection for one remote participant. */
    fun peerFor(peerHash: String): PeerConnection? {
        peers[peerHash]?.let { return it }
        val f = ensureFactory()
        val pc = f.createPeerConnection(iceConfig(), object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                onLocalIce(peerHash, candidate)
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {
                // Removal notifications need no signaling action here: the
                // remote side simply stops using those candidates.
            }

            override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                val track = transceiver.receiver.track()
                if (track is VideoTrack) onRemoteVideo(peerHash, track)
            }

            override fun onAddStream(stream: MediaStream) {
                // Unified-plan delivers tracks via onTrack; this legacy
                // callback is a fallback for builds that still fire it.
                for (t in stream.videoTracks) onRemoteVideo(peerHash, t)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                onIceState(peerHash, state)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
        }) ?: return null
        // The host sends its local tracks to every viewer; a viewer adds
        // none (receive-only), which the offer/answer SDP reflects.
        localVideoTrack?.let { pc.addTrack(it, listOf("n3xlive-stream")) }
        localAudioTrack?.let { pc.addTrack(it, listOf("n3xlive-stream")) }
        peers[peerHash] = pc
        return pc
    }

    private fun sdpObserver(
        onSetOk: () -> Unit = {},
        onCreateOk: (SessionDescription) -> Unit = {},
    ): SdpObserver {
        return object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) = onCreateOk(desc)
            override fun onSetSuccess() = onSetOk()
            override fun onCreateFailure(error: String) {}
            override fun onSetFailure(error: String) {}
        }
    }

    /** Host side: build an offer for one viewer and report it via callback. */
    fun makeOffer(peerHash: String) {
        val pc = peerFor(peerHash) ?: return
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(sdpObserver(), desc)
                onLocalDescription(peerHash, "offer", desc.description)
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String) {}
            override fun onSetFailure(error: String) {}
        }, MediaConstraints())
    }

    /** Viewer side: take the host's offer, answer it, report the answer. */
    fun handleOffer(peerHash: String, sdp: String) {
        val pc = peerFor(peerHash) ?: return
        val remote = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(sdpObserver(onSetOk = {
            remoteDescSet += peerHash
            flushIce(peerHash, pc)
            pc.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription) {
                    pc.setLocalDescription(sdpObserver(), desc)
                    onLocalDescription(peerHash, "answer", desc.description)
                }

                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String) {}
                override fun onSetFailure(error: String) {}
            }, MediaConstraints())
        }), remote)
    }

    /** Host side: take a viewer's answer. */
    fun handleAnswer(peerHash: String, sdp: String) {
        val pc = peers[peerHash] ?: return
        val remote = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(sdpObserver(onSetOk = {
            remoteDescSet += peerHash
            flushIce(peerHash, pc)
        }), remote)
    }

    fun handleIce(peerHash: String, candidate: IceCandidate) {
        val pc = peers[peerHash] ?: return
        if (peerHash !in remoteDescSet) {
            pendingIce.getOrPut(peerHash) { mutableListOf() } += candidate
        } else {
            pc.addIceCandidate(candidate)
        }
    }

    private fun flushIce(peerHash: String, pc: PeerConnection) {
        val queued = pendingIce.remove(peerHash) ?: return
        for (c in queued) pc.addIceCandidate(c)
    }

    fun closePeer(peerHash: String) {
        peers.remove(peerHash)?.let {
            try { it.close() } catch (e: Exception) { /* already gone */ }
            try { it.dispose() } catch (e: Exception) { /* already gone */ }
        }
        remoteDescSet -= peerHash
        pendingIce.remove(peerHash)
    }

    fun dispose() {
        for (hash in peers.keys.toList()) closePeer(hash)
        try { capturer?.stopCapture() } catch (e: Exception) { /* interrupted */ }
        capturer?.dispose()
        surfaceHelper?.dispose()
        localVideoTrack?.dispose()
        localAudioTrack?.dispose()
        videoSource?.dispose()
        audioSource?.dispose()
        factory?.dispose()
        eglBase.release()
    }
}
