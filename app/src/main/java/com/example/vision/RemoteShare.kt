package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.YuvHelper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 遠端觀看：把前後鏡頭的畫面即時分享給另一台手機（觀看端用瀏覽器開 view.html）。
 * 和網頁版 web/js/share.js 相同的協定（配對碼 → ntfy 頻道＋AES-GCM 金鑰；hello → offer → answer；不用 trickle）。
 * 畫面走 WebRTC 點對點（DTLS-SRTP 加密），不經過伺服器；只用 STUN，沒有 TURN 轉接。
 * 兩個鏡頭各一個影像軌：0＝主鏡頭，1＝第二鏡頭（雙鏡頭開著才有畫面）。沒有聲音。
 */
class RemoteShare(private val context: Context) {
    companion object {
        private const val TAG = "RemoteShare"
        const val MAX_VIEWERS = 3
        private const val CHUNK = 3000
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        /** 每個鏡頭最多 15 fps */
        private const val MIN_GAP_MS = 66L
        private const val MAX_BITRATE = 1_000_000

        fun newCode(): String {
            val r = SecureRandom()
            return (1..10).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("")
        }
        fun viewUrl(code: String) = "https://vision-app-pwa.pages.dev/view.html#$code"
        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun rid() = hex(ByteArray(6).also { SecureRandom().nextBytes(it) })
    }

    /** 觀看人數變了（任何執行緒） */
    var onChange: ((Int) -> Unit)? = null
    /** 兩個鏡頭的名字（「後鏡頭」「前鏡頭」） */
    var labels: () -> List<String> = { listOf("鏡頭 1", "鏡頭 2") }

    private val id = rid()
    private val net = Executors.newSingleThreadExecutor()
    private val rtc = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    private var listenThread: Thread? = null
    private var server = ""; private var topic = ""; private var key: SecretKeySpec? = null
    private val parts = HashMap<String, Array<String?>>()

    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private val sources = arrayOfNulls<VideoSource>(2)
    private val tracks = arrayOfNulls<VideoTrack>(2)
    private val peers = ConcurrentHashMap<String, PeerConnection>()
    private val connected = ConcurrentHashMap.newKeySet<String>()
    private val lastFrame = LongArray(2)
    private val rgba = arrayOfNulls<ByteBuffer>(2)

    val viewers: Int get() = connected.size
    val active: Boolean get() = running

    fun start(server: String, code: String) {
        stop()
        this.server = server.trimEnd('/').ifEmpty { "https://ntfy.sh" }
        topic = "vs-" + hex(sha("vision-share-topic:$code")).take(32)
        key = SecretKeySpec(sha("vision-share-key:$code"), "AES")
        running = true
        listenThread = Thread({ listen() }, "RemoteShare").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        listenThread?.interrupt(); listenThread = null
        rtc.execute {
            peers.values.forEach { it.close() }
            peers.clear(); connected.clear()
            onChange?.invoke(0)
        }
    }

    /** 程式結束時呼叫 */
    fun close() {
        stop()
        rtc.execute {
            tracks.forEach { it?.dispose() }; sources.forEach { it?.dispose() }
            factory?.dispose(); factory = null; egl?.release(); egl = null
        }
        rtc.shutdown(); net.shutdown()
    }

    /** 分析執行緒每一幀呼叫（cam：0＝主鏡頭，1＝第二鏡頭）；沒人在看就馬上回傳 */
    fun frame(cam: Int, bmp: Bitmap, rotation: Int) {
        if (!running || connected.isEmpty()) return
        val src = sources[cam] ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrame[cam] < MIN_GAP_MS) return
        lastFrame[cam] = now
        try {
            val w = bmp.width and 1.inv(); val h = bmp.height and 1.inv()
            if (w < 2 || h < 2 || bmp.config != Bitmap.Config.ARGB_8888) return
            val need = bmp.rowBytes * bmp.height
            val buf = rgba[cam]?.takeIf { it.capacity() >= need } ?: ByteBuffer.allocateDirect(need).also { rgba[cam] = it }
            buf.clear(); bmp.copyPixelsToBuffer(buf); buf.rewind()
            val i420 = JavaI420Buffer.allocate(w, h)
            // Android 的 ARGB_8888 在記憶體裡是 R,G,B,A，就是 libyuv 的「ABGR」
            YuvHelper.ABGRToI420(buf, bmp.rowBytes, i420.dataY, i420.strideY, i420.dataU, i420.strideU, i420.dataV, i420.strideV, w, h)
            val f = VideoFrame(i420, rotation, now * 1_000_000L)
            src.capturerObserver.onFrameCaptured(f)
            f.release()
        } catch (t: Throwable) {
            Log.w(TAG, "送畫面失敗", t)
        }
    }

    // ---------------- WebRTC ----------------

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        val e = EglBase.create().also { egl = it }
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
            .createPeerConnectionFactory()
        for (i in 0..1) {
            val s = f.createVideoSource(false)
            s.capturerObserver.onCapturerStarted(true)
            sources[i] = s
            tracks[i] = f.createVideoTrack("cam$i", s)
        }
        factory = f
        return f
    }

    private fun iceServers() = listOf(
        PeerConnection.IceServer.builder(listOf("stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478")).createIceServer())

    private fun onHello(viewer: String) = rtc.execute {
        if (!running) return@execute
        connected.remove(viewer)
        if (peers.size >= MAX_VIEWERS) peers.entries.filter { it.key !in connected }.forEach { it.value.close(); peers.remove(it.key) }
        if (peers.size >= MAX_VIEWERS) { send(JSONObject().put("t", "full").put("to", viewer)); return@execute }
        peers.remove(viewer)?.close()
        val f = ensureFactory()
        var gatherDone: (() -> Unit)? = null
        var self: PeerConnection? = null
        val config = PeerConnection.RTCConfiguration(iceServers()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) rtc.execute { gatherDone?.invoke(); gatherDone = null }
            }
            override fun onIceCandidate(c: IceCandidate) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(d: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                rtc.execute {
                    val me = self
                    if (me == null || peers[viewer] !== me) return@execute     // 已經換成新的連線（同一個觀看者重連）
                    when (s) {
                        PeerConnection.PeerConnectionState.CONNECTED -> connected.add(viewer)
                        PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> {
                            connected.remove(viewer); peers.remove(viewer, me)
                            if (s == PeerConnection.PeerConnectionState.FAILED) me.close()
                        }
                        PeerConnection.PeerConnectionState.DISCONNECTED -> connected.remove(viewer)
                        else -> {}
                    }
                    onChange?.invoke(connected.size)
                }
            }
        }) ?: return@execute
        self = pc
        peers[viewer] = pc
        for (t in tracks) {
            val tr = pc.addTransceiver(t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("s")))
            try {
                val p = tr.sender.parameters
                p.encodings.forEach { it.maxBitrateBps = MAX_BITRATE }
                tr.sender.parameters = p
            } catch (e: Throwable) { Log.w(TAG, "設定位元率失敗", e) }
        }
        pc.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) {
                pc.setLocalDescription(object : Sdp() {
                    override fun onSetSuccess() {
                        rtc.execute {
                            var sent = false
                            val sendOffer = {
                                if (!sent && peers[viewer] === pc) {
                                    sent = true
                                    val sdp = pc.localDescription?.description
                                    if (sdp != null) send(JSONObject().put("t", "offer").put("from", id).put("to", viewer).put("sdp", sdp)
                                        .put("cams", JSONArray(labels())))
                                }
                            }
                            if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) sendOffer()
                            else {
                                gatherDone = sendOffer
                                // 最多等 4 秒
                                Thread { Thread.sleep(4000); rtc.execute { sendOffer() } }.start()
                            }
                        }
                    }
                }, d)
            }
        }, MediaConstraints())
    }

    private fun onAnswer(viewer: String, sdp: String) = rtc.execute {
        val pc = peers[viewer] ?: return@execute
        if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return@execute
        pc.setRemoteDescription(Sdp(), SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun onBye(viewer: String) = rtc.execute {
        peers.remove(viewer)?.close(); connected.remove(viewer); onChange?.invoke(connected.size)
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { Log.w(TAG, "SDP 建立失敗：$e") }
        override fun onSetFailure(e: String?) { Log.w(TAG, "SDP 設定失敗：$e") }
    }

    // ---------------- 訊號（ntfy，加密） ----------------

    private fun handle(msg: JSONObject) {
        when (msg.optString("t")) {
            "hello" -> msg.optString("from").takeIf { it.isNotEmpty() }?.let { onHello(it) }
            "answer" -> if (msg.optString("to") == id) onAnswer(msg.optString("from"), msg.optString("sdp"))
            "bye" -> onBye(msg.optString("from"))
        }
    }

    private fun send(obj: JSONObject) = net.execute {
        try {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val d = Base64.encodeToString(iv + c.doFinal(obj.toString().toByteArray()), Base64.NO_WRAP)
            val m = rid(); val k = (d.length + CHUNK - 1) / CHUNK
            for (n in 0 until k) {
                val body = JSONObject().put("m", m).put("n", n).put("k", k).put("d", d.substring(n * CHUNK, minOf(d.length, (n + 1) * CHUNK))).toString()
                val conn = URL("$server/$topic").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.connectTimeout = 10_000; conn.readTimeout = 10_000; conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.responseCode; conn.disconnect()
            }
        } catch (e: Exception) { Log.w(TAG, "送不出去", e) }
    }

    private fun receive(line: String) {
        try {
            val ev = JSONObject(line)
            if (ev.optString("event") != "message") return
            val body = JSONObject(ev.optString("message"))
            val m = body.getString("m"); val n = body.getInt("n"); val k = body.getInt("k")
            if (k !in 1..40 || n !in 0 until k) return
            val arr = parts.getOrPut(m) { arrayOfNulls(k) }
            if (arr.size != k) return
            arr[n] = body.getString("d")
            if (arr.any { it == null }) { if (parts.size > 50) parts.clear(); return }
            parts.remove(m)
            val all = Base64.decode(arr.joinToString(""), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all, 0, 12))
            handle(JSONObject(String(c.doFinal(all, 12, all.size - 12))))
        } catch (e: Exception) { /* 不是我們的、或配對碼不對：不理 */ }
    }

    /** 一直聽 ntfy 頻道（斷了就重連） */
    private fun listen() {
        var wait = 1000L
        while (running) {
            try {
                val conn = URL("$server/$topic/json").openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000; conn.readTimeout = 90_000     // ntfy 每 45 秒送 keepalive
                BufferedReader(InputStreamReader(conn.inputStream)).use { r ->
                    wait = 1000L
                    while (running) { val line = r.readLine() ?: break; if (line.isNotBlank()) receive(line) }
                }
                conn.disconnect()
            } catch (e: Exception) {
                if (!running) break
                Log.w(TAG, "訊號連線中斷，${wait / 1000} 秒後重連", e)
                try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
                wait = minOf(wait * 2, 30_000L)
            }
        }
    }
}
