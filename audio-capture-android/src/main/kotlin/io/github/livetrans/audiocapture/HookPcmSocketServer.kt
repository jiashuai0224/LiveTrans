package io.github.livetrans.audiocapture

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives normalized 16 kHz mono PCM16 frames from the TikTok process.
 *
 * The abstract-namespace socket is private to this device. Every accepted connection is
 * authenticated against TikTok's Linux UID before any audio is read. Frames are length-bounded
 * and timestamped by the producer; malformed clients are disconnected without affecting capture.
 */
class HookPcmSocketServer(
    private val expectedPeerUid: Int,
    private val receiver: HookAudioCaptureAdapter,
    private val socketName: String = SOCKET_NAME,
    private val onAudioFrame: (Int) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
) : PcmAudioSource {
    private val running = AtomicBoolean(false)
    @Volatile private var listener: PlaybackCaptureListener? = null
    @Volatile private var server: LocalServerSocket? = null
    private val clients = ConcurrentHashMap.newKeySet<LocalSocket>()
    @Volatile private var worker: Thread? = null

    override fun start(listener: PlaybackCaptureListener) {
        check(running.compareAndSet(false, true)) { "Hook PCM socket already started" }
        this.listener = listener
        try {
            receiver.start(listener)
            runCatching {
                onDiagnostic("Hook PCM socket bind starting name=" + socketName)
            }
            server = LocalServerSocket(socketName)
            runCatching {
                onDiagnostic("Hook PCM socket server listening name=" + socketName + " expectedTikTokUid=" + expectedPeerUid)
            }
            val acceptThread = Thread(::acceptLoop, "LiveTrans-HookPcm").apply {
                isDaemon = true
            }
            worker = acceptThread
            acceptThread.start()
        } catch (t: Throwable) {
            running.set(false)
            clients.toList().forEach { socket -> runCatching { socket.close() } }
            clients.clear()
            runCatching { server?.close() }
            server = null
            worker?.interrupt()
            worker = null
            runCatching { receiver.close() }
            this.listener = null
            runCatching {
                onDiagnostic(
                    "Hook PCM socket startup failed name=" + socketName +
                        " exception=" + t.javaClass.simpleName +
                        " message=" + (t.message ?: "unknown")
                )
            }
            throw t
        }
    }

    override fun setAcceptingAudio(active: Boolean) {
        // A logical media/session boundary is not a transport boundary. Keep the authenticated
        // TikTok sender connected and drain/drop frames while the receiver gate is closed;
        // disconnecting here makes every subtitle reset trigger a sender reconnect storm.
        receiver.setAcceptingAudio(active)
        onDiagnostic("Hook PCM receiver acceptingAudio=" + active +
            " connectedClients=" + clients.size + " transportPreserved=true")
    }

    override fun latestCaptureTimestampMs(): Long = receiver.latestCaptureTimestampMs()

    private fun acceptLoop() {
        while (running.get()) {
            val accepted = try {
                server?.accept() ?: break
            } catch (t: Throwable) {
                if (running.get()) report("Hook PCM socket accept failed", t)
                break
            }
            try {
                val peerUid = accepted.peerCredentials.uid
                if (peerUid != expectedPeerUid) {
                    accepted.close()
                    report("Rejected Hook PCM peer uid=$peerUid", null)
                    onDiagnostic("Rejected Hook PCM connection peerUid=" + peerUid + " expectedUid=" + expectedPeerUid)
                    continue
                }
                // Do not let an idle TikTok process monopolize accept(): each authenticated process
                // gets its own reader so the process that actually owns the AudioTrack can deliver PCM.
                clients.add(accepted)
                Log.i(TAG, "Authenticated TikTok PCM client connected uid=$peerUid activeClients=${clients.size}")
                onDiagnostic("Authenticated TikTok PCM client uid=" + peerUid + " activeClients=" + clients.size)
                Thread({
                    try {
                        readFrames(accepted)
                    } catch (t: Throwable) {
                        if (running.get() && t !is EOFException) {
                            report("Hook PCM client disconnected", t)
                        }
                    } finally {
                        clients.remove(accepted)
                        runCatching { accepted.close() }
                        Log.i(TAG, "TikTok PCM client disconnected activeClients=${clients.size}")
                        onDiagnostic("TikTok PCM client disconnected activeClients=" + clients.size)
                    }
                }, "LiveTrans-HookPcmClient").apply {
                    isDaemon = true
                    start()
                }
            } catch (t: Throwable) {
                clients.remove(accepted)
                runCatching { accepted.close() }
                if (running.get() && t !is EOFException) report("Hook PCM client setup failed", t)
            }
        }
    }

    private fun readFrames(socket: LocalSocket) {
        val input = DataInputStream(socket.inputStream)
        var firstFrameLogged = false
        var frameCount = 0L
        var acceptedFrameCount = 0L
        var lastStreamId = 0
        // LocalSocket.isClosed() is not implemented on some Android releases and throws
        // UnsupportedOperationException. A closed socket is already surfaced by readInt/readFully.
        while (running.get()) {
            val magic = input.readInt()
            val version = input.readUnsignedShort()
            val payloadSize = input.readInt()
            val timestampMs = input.readLong()
            val streamId = input.readInt()
            if (magic != FRAME_MAGIC || version != PROTOCOL_VERSION ||
                payloadSize < MIN_FRAME_BYTES || payloadSize > MAX_FRAME_BYTES ||
                payloadSize % 2 != 0
            ) {
                throw IOException("Invalid Hook PCM frame header")
            }
            val pcm = ByteArray(payloadSize)
            input.readFully(pcm)
            if (streamId != lastStreamId) {
                onDiagnostic("TikTok AudioTrack stream identity changed old=" + lastStreamId + " new=" + streamId)
                lastStreamId = streamId
            }
            val accepted = receiver.submitFrame(pcm, timestampMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime())
            if (accepted) {
                acceptedFrameCount += 1
                // Report audio activity only when the selected source gate accepted the frame.
                // Frames drained while another source is selected must not resurrect an
                // automatic Hook media session or refresh its idle timer.
                runCatching { onAudioFrame(streamId) }
            }
            frameCount += 1
            if (!firstFrameLogged) {
                firstFrameLogged = true
                Log.i(TAG, "First TikTok PCM frame received: bytes=$payloadSize timestamp=$timestampMs accepted=$accepted")
                onDiagnostic("First TikTok PCM frame bytes=" + payloadSize + " timestamp=" + timestampMs + " accepted=" + accepted)
            } else if (frameCount % 500L == 0L) {
                Log.i(TAG, "TikTok PCM frames received=$frameCount accepted=$acceptedFrameCount receiverGateAccepted=$accepted")
                onDiagnostic("TikTok PCM progress frames=" + frameCount + " acceptedFrames=" + acceptedFrameCount + " lastFrameBytes=" + payloadSize + " lastTimestamp=" + timestampMs + " lastAccepted=" + accepted)
            }
        }
    }

    private fun report(message: String, error: Throwable?) {
        runCatching { listener?.onCaptureError(message, error) }
    }

    override fun close() {
        val wasRunning = running.getAndSet(false)
        // Always release partially initialized resources, even when start() failed after
        // allocating the LocalServerSocket but before the accept thread became active.
        runCatching { receiver.close() }
        clients.toList().forEach { socket -> runCatching { socket.close() } }
        clients.clear()
        runCatching { server?.close() }
        server = null
        worker?.interrupt()
        worker = null
        listener = null
        runCatching {
            onDiagnostic("Hook PCM socket closed name=" + socketName + " wasRunning=" + wasRunning)
        }
    }

    companion object {
        private const val TAG = "LiveTransHookPcm"
        const val SOCKET_NAME = "livetrans_hook_pcm_v1"
        const val FRAME_MAGIC = 0x53535043 // "SSPC"
        const val PROTOCOL_VERSION = 2
        const val MIN_FRAME_BYTES = 320 // 10 ms at 16 kHz mono PCM16
        const val MAX_FRAME_BYTES = 32 * 1024
    }
}
