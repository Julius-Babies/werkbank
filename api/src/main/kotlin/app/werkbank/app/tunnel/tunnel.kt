package app.werkbank.app.tunnel

import app.werkbank.plugins.auth.AUTH_USER_JWT
import app.werkbank.plugins.auth.UserPrincipal
import app.werkbank.shared.tunnel.ClientMessage
import app.werkbank.shared.tunnel.ServerMessage
import app.werkbank.shared.tunnel.StreamCancelledException
import app.werkbank.shared.tunnel.StreamOverflowException
import app.werkbank.shared.tunnel.StreamQueue
import app.werkbank.shared.tunnel.TunnelFlowControl
import app.werkbank.shared.tunnel.TunnelCheckpoint
import app.werkbank.shared.tunnel.TUNNEL_ALREADY_RUNNING_REASON
import app.werkbank.shared.tunnel.TunnelFrame
import app.werkbank.shared.tunnel.toCloseReasonMessage
import app.werkbank.shared.tunnel.json
import app.werkbank.shared.tunnel.rawChunks
import app.werkbank.util.launchConnectionJob
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import org.koin.ktor.ext.inject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

typealias RequestId = Uuid

fun Route.tunnel() {

    val tunnelManager by inject<TunnelManager>()

    authenticate(AUTH_USER_JWT) {
        webSocket {
            val user = call.principal<UserPrincipal>()!!
            val connection = TunnelInstance(
                webSocketSession = this,
                flowControl = call.request.headers[TunnelFlowControl.HEADER] == TunnelFlowControl.VERSION,
            )

            // One tunnel per account: a second one would make it ambiguous which client a proxied
            // request belongs to. Only a live tunnel blocks; a stale one is replaced by tryRegister.
            if (!tunnelManager.tryRegister(user.user, connection)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, TUNNEL_ALREADY_RUNNING_REASON))
                return@webSocket
            }

            // ktor's ping queues behind the proxied traffic and times out under load; the tunnel
            // has its own ping and judges liveness by [TunnelInstance.isAlive] instead.
            pingIntervalMillis = PINGER_DISABLED

            connection.announceFlowControl()
            launchConnectionJob(call.application, "tunnel-flow-credit") {
                connection.flow.sendCredits { requestId, bytes ->
                    connection.send(ServerMessage.Credit(requestId, bytes))
                }
            }

            launchConnectionJob(call.application, "tunnel-ping") {
                while (true) {
                    connection.ping()
                    delay(TunnelInstance.PING_INTERVAL)
                }
            }

            // Separate from the ping: a send on a dead socket can block forever, this check must not.
            launchConnectionJob(call.application, "tunnel-watchdog") {
                while (connection.isAlive) delay(TunnelInstance.PING_INTERVAL)
                // Free the account's slot now instead of when the OS notices the socket is gone.
                call.application.environment.log.info(
                    "Tunnel of user {} sent nothing for {}s, closing it",
                    user.user.id.value,
                    TunnelInstance.STALE_AFTER.inWholeSeconds,
                )
                connection.terminate()
            }

            try {
                for (frame in incoming) {
                    // Any frame counts: under load a pong arrives seconds late while data keeps flowing.
                    connection.markAlive()
                    // Guarded per frame: this loop is the tunnel's only reader, so an exception from
                    // one request's sink would close the socket and take every other request on it
                    // down with it.
                    try {
                        when (frame) {
                            is Frame.Binary -> {
                                val bytes = frame.readBytes()
                                if (bytes.size < TunnelFrame.HEADER_SIZE) continue
                                // Both HTTP response bodies and WebSocket binary frames arrive as raw binary
                                // frames (see [TunnelFrame]); the flags byte says which, so we route the
                                // payload straight to its sink without any base64 round-trip.
                                val requestId = TunnelFrame.requestId(bytes)
                                val payload = TunnelFrame.payload(bytes)
                                if (TunnelFrame.isWebSocket(bytes)) {
                                    connection.dispatchWsBinary(requestId, payload, TunnelFrame.isFin(bytes))
                                } else {
                                    connection.dispatchBinary(requestId, payload)
                                }
                            }

                            is Frame.Text -> {
                                when (val message = json.decodeFromString<ClientMessage>(frame.readText())) {
                                    is ClientMessage.Ping ->
                                        sendSerialized<ServerMessage>(ServerMessage.Pong(message.requestId))
                                    is ClientMessage.Pong -> connection.onPongReceived(message.requestId)
                                    is ClientMessage.Credit -> connection.flow.onCredit(message.requestId, message.bytes)
                                    else -> connection.dispatch(message)
                                }
                            }

                            else -> {}
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        call.application.environment.log.warn(
                            "Tunnel of user {} could not handle a frame, keeping the tunnel open",
                            user.user.id.value,
                            e,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                call.application.environment.log.info("Tunnel connection closed: {}", e.message)
            } finally {
                tunnelManager.onTunnelClosed(user.user, connection)
            }
        }
    }
}

/**
 * A consumer of the client messages that belong to one request id. The [TunnelInstance] multiplexer
 * routes every incoming [ClientMessage] to the sink registered under [ClientMessage.requestId]; it
 * neither knows nor cares whether that sink is an HTTP [ProxyRequest] or a [WsBridge].
 */
interface MessageSink {
    // None of these may suspend: they run on the tunnel's single reader loop, and a sink that waits for
    // its consumer would hold up every other request and the pongs along with it.
    fun onClientMessage(message: ClientMessage)

    /**
     * Raw binary body bytes routed to this sink's request id (HTTP response body chunks). Defaulted
     * to a no-op because only [ProxyRequest] carries a binary body; a [WsBridge] never receives one.
     */
    fun onBinaryBody(bytes: ByteArray) {}

    /**
     * A raw WebSocket binary frame routed to this sink's request id. Defaulted to a no-op because
     * only [WsBridge] carries WebSocket frames; a [ProxyRequest] never receives one.
     */
    fun onWsBinary(bytes: ByteArray, fin: Boolean) {}

    /** Invoked when the whole tunnel goes away, so the sink can release everyone waiting on it. */
    fun onClosed(cause: Throwable?)
}

/**
 * Something the overview UI can list and observe: an HTTP [ProxyRequest] or a [WsBridge]. Both expose
 * their evolving state as a [snapshot] so consumers can render and stream it uniformly.
 */
sealed interface TrackedRequest {
    val requestId: RequestId
    val snapshot: StateFlow<TunnelRequestRecord>
}

/**
 * One physical tunnel WebSocket, acting purely as a multiplexer: it owns the socket, the ping/pong
 * liveness probe and the routing table from request id to [MessageSink]. The per-request lifecycle
 * (status transitions, response streaming) lives in [ProxyRequest], not here.
 */
class TunnelInstance(
    val webSocketSession: DefaultWebSocketServerSession,
    flowControl: Boolean = false,
) {
    private val sinks = ConcurrentHashMap<RequestId, MessageSink>()

    val flow = TunnelFlowControl(flowControl)

    /** Holds back every send until the client learned whether flow control is on; see [announceFlowControl]. */
    private val announced = CompletableDeferred<Unit>()

    private val live = LiveRequests<TrackedRequest>(MAX_COMPLETED_REQUESTS)

    /**
     * The running requests on this tunnel plus the most recently completed ones (see [LiveRequests]).
     * Observe each one's own [TrackedRequest.snapshot].
     */
    val requests: StateFlow<List<TrackedRequest>> = live.items

    private val _pingMs = MutableStateFlow<Long?>(null)
    val pingMs: StateFlow<Long?> = _pingMs

    @Volatile
    private var lastFrameAt: Long = System.currentTimeMillis()

    /** Called by the tunnel's reader for every incoming frame. */
    fun markAlive() {
        lastFrameAt = System.currentTimeMillis()
    }

    /**
     * Whether this tunnel is still usable. False once the socket's scope is gone, or once the client
     * sent nothing for [STALE_AFTER] — a half-open TCP connection stays `isActive` for as long as the
     * OS keeps it around. Any frame counts, not just pongs, which queue behind body data under load.
     */
    val isAlive: Boolean
        get() = webSocketSession.isActive &&
            System.currentTimeMillis() - lastFrameAt < STALE_AFTER.inWholeMilliseconds

    /** Registers a new outgoing HTTP request and returns its live handle. Call [ProxyRequest.send] to fire it. */
    fun startRequest(record: TunnelRequestRecord, scope: CoroutineScope): ProxyRequest {
        flow.openStream(record.requestId)
        val request = ProxyRequest(record, this, scope)
        sinks[record.requestId] = request
        live.add(record.requestId, request)
        return request
    }

    /** Routes an incoming client message to whatever sink owns its request id. */
    fun dispatch(message: ClientMessage) {
        if (message is ClientMessage.WsText) flow.onReceived(message.text.length)
        sinks[message.requestId]?.onClientMessage(message)
    }

    /** Routes raw binary body bytes (an HTTP response body chunk) to the sink owning [requestId]. */
    fun dispatchBinary(requestId: RequestId, bytes: ByteArray) {
        flow.onReceived(bytes.size)
        sinks[requestId]?.onBinaryBody(bytes)
    }

    /** Routes a raw WebSocket binary frame to the sink owning [requestId]. */
    fun dispatchWsBinary(requestId: RequestId, bytes: ByteArray, fin: Boolean) {
        flow.onReceived(bytes.size)
        sinks[requestId]?.onWsBinary(bytes, fin)
    }

    /**
     * The one place a request ends on this tunnel: it stops receiving messages, its flow control stream
     * closes and it leaves the running requests. Idempotent, may be called concurrently.
     */
    internal fun release(requestId: RequestId) {
        sinks.remove(requestId)
        flow.closeStream(requestId)
        live.release(requestId)
    }

    /**
     * Must be the tunnel's first message: the client tells from it whether flow control is on, before
     * it sees the first request. Every other send waits for it.
     */
    suspend fun announceFlowControl() {
        try {
            if (flow.enabled) webSocketSession.sendSerialized<ServerMessage>(ServerMessage.FlowControl)
        } finally {
            announced.complete(Unit)
        }
    }

    suspend fun send(message: ServerMessage) {
        announced.await()
        webSocketSession.sendSerialized<ServerMessage>(message)
    }

    /** Sends a binary payload (all of which is flow-controlled), waiting for credit first. */
    suspend fun sendBinary(requestId: RequestId, bytes: ByteArray, flags: Int = 0) {
        flow.awaitSend(requestId, bytes.size)
        announced.await()
        webSocketSession.send(Frame.Binary(true, TunnelFrame.encode(requestId, flags, bytes)))
    }

    /** Tells the client to stop streaming the response of [requestId]. Never suspends. */
    internal fun cancelStream(requestId: RequestId) {
        if (!flow.enabled) return
        webSocketSession.launch {
            try {
                send(ServerMessage.HttpCancel(requestId))
            } catch (_: Exception) {
                // The tunnel itself is gone, and with it the stream.
            }
        }
    }

    /** Registers a WebSocket proxy connection, performs the open handshake and returns its live bridge. */
    suspend fun startWsProxy(record: TunnelRequestRecord): WsBridge {
        flow.openStream(record.requestId)
        val bridge = WsBridge(record, this)
        sinks[record.requestId] = bridge
        live.add(record.requestId, bridge)

        send(
            ServerMessage.WsOpen(
                requestId = record.requestId,
                project = record.projectName,
                service = record.serviceName,
                path = record.uri,
                headers = record.requestHeaders.toHeaderLines(),
                subdomain = record.subdomain,
            )
        )

        val responseHeaderLines = withTimeoutOrNull(30.seconds) { bridge.awaitOpened() }
        if (responseHeaderLines == null) {
            bridge.close()
            throw TunnelClosedException("WebSocket proxy timed out waiting for client")
        }
        bridge.markEstablished(responseHeaderLines)
        return bridge
    }

    private val pingLock = Any()
    private var pendingPingId: Uuid? = null
    private var pendingPingSentAt: Long = 0

    /** Only measures the round trip time for the overview; liveness is [isAlive]. */
    suspend fun ping() {
        val pingId = Uuid.random()
        synchronized(pingLock) {
            pendingPingId = pingId
            pendingPingSentAt = System.currentTimeMillis()
        }
        send(ServerMessage.Ping(pingId))
    }

    fun onPongReceived(requestId: Uuid) {
        synchronized(pingLock) {
            // A late pong for an earlier ping would pair with the wrong start time.
            if (requestId != pendingPingId) return
            pendingPingId = null
            _pingMs.value = System.currentTimeMillis() - pendingPingSentAt
        }
    }

    fun close() {
        sinks.values.forEach { it.onClosed(TunnelClosedException()) }
        sinks.clear()
        flow.closeAll()
        announced.complete(Unit)
    }

    /**
     * Hard-kills the socket and everything riding on it. Used for a tunnel that no longer answers,
     * where a graceful [DefaultWebSocketServerSession.close] would just block on the dead connection.
     * Cancelling the session ends its reader loop, which unregisters the tunnel on its way out.
     */
    fun terminate() {
        close()
        webSocketSession.cancel()
    }

    companion object {
        val PING_INTERVAL = 3.seconds

        /** No frame for this long means the client is gone, whatever the socket still claims. */
        val STALE_AFTER = 30.seconds

        /** How many completed requests stay listed for dashboards that connect after they finished. */
        private const val MAX_COMPLETED_REQUESTS = 500
    }
}

/**
 * The live handle for a single HTTP request flowing through a tunnel. Once [send] is called it owns
 * the whole downstream lifecycle: it consumes the client's messages, drives the status transitions
 * on its own [snapshot] and streams the response body. The tunnel only feeds it messages.
 */
class ProxyRequest internal constructor(
    initial: TunnelRequestRecord,
    private val connection: TunnelInstance,
    private val scope: CoroutineScope,
) : MessageSink, TrackedRequest {

    override val requestId: RequestId = initial.requestId

    private val _snapshot = MutableStateFlow(initial)

    /** The observable state of this request; every phase transition emits a new value. */
    override val snapshot: StateFlow<TunnelRequestRecord> = _snapshot

    // Control messages and raw body chunks share one FIFO so the response body stays ordered relative
    // to the http.response header message and the http.end that closes the stream. A slow browser
    // fills only this queue; see onBinaryBody for what happens when it overflows.
    private val inbox = StreamQueue<Inbound>(MAX_BUFFERED_RESPONSE_BYTES) { (it as? Inbound.Body)?.bytes?.size ?: 0 }
    private val responseBodyChannel = ByteChannel()
    private val responseBodyCredit = connection.flow.streamCredit(requestId)
    private val response = CompletableDeferred<TunnelResponse>()
    private val cancelled = AtomicBoolean(false)

    private sealed interface Inbound {
        data class Control(val message: ClientMessage) : Inbound
        class Body(val bytes: ByteArray) : Inbound
    }

    /** Sends the request (headers, body, end) over the tunnel and starts consuming the response. */
    suspend fun send(body: ByteReadChannel?) {
        val snap = _snapshot.value
        connection.send(
            ServerMessage.HttpRequest(
                requestId = requestId,
                project = snap.projectName,
                service = snap.serviceName,
                path = snap.uri,
                method = snap.method,
                headers = snap.requestHeaders.toHeaderLines(),
                subdomain = snap.subdomain,
            )
        )

        // Consumed right away: the response may end the request while its body is still going out,
        // which also stops the body (see finish/fail) instead of leaving it waiting for credit.
        scope.launch { consume() }

        // Bodyless requests skip the http.end frame: the host only uses it to close the request-body
        // channel, which it never creates for bodyless methods — one JSON frame saved per GET.
        if (body != null) {
            try {
                body.rawChunks { connection.sendBinary(requestId, it) }
                connection.send(ServerMessage.HttpEnd(requestId))
            } catch (e: StreamCancelledException) {
                // The request ended before its body was through; awaitResponse tells how. Whoever still
                // writes into the body (e.g. the proxy's tee) would otherwise wait for a reader forever.
                body.cancel(e)
            }
        }
        _snapshot.update { it.copy(sentToTunnelAt = it.sentToTunnelAt ?: System.currentTimeMillis()) }
    }

    /** Suspends until response headers arrive; throws [TimeoutException]/[ServerNotRunningException]/[TunnelClosedException]. */
    suspend fun awaitResponse(): TunnelResponse = response.await()

    override fun onClientMessage(message: ClientMessage) {
        inbox.offer(Inbound.Control(message))
    }

    override fun onBinaryBody(bytes: ByteArray) {
        // Waiting here would stall the whole tunnel. With flow control the host never gets this far
        // ahead; without it, it can't be asked to slow down, and giving up on this one response is
        // the lesser evil.
        if (!inbox.offer(Inbound.Body(bytes))) {
            fail(StreamOverflowException(
                "The browser did not keep up with the response; more than " +
                    "${MAX_BUFFERED_RESPONSE_BYTES / (1024 * 1024)} MiB were waiting to be delivered"
            ))
        }
    }

    override fun onClosed(cause: Throwable?) {
        inbox.close(cause ?: TunnelClosedException())
    }

    /**
     * Records a terminal failure that originates outside the tunnel — e.g. the response could not be
     * streamed to the browser. Idempotent: an already-recorded error/completion is kept.
     */
    fun fail(cause: Throwable) {
        if (!response.isCompleted) response.completeExceptionally(cause)
        responseBodyChannel.close(cause)
        _snapshot.update {
            it.copy(
                error = it.error ?: cause.message ?: cause::class.simpleName ?: "Request failed",
                completedAt = it.completedAt ?: System.currentTimeMillis(),
            )
        }
        connection.release(requestId)
        inbox.cancel()
        // The host may still be streaming the response; a cancel for a request it's done with is ignored.
        if (cancelled.compareAndSet(false, true)) connection.cancelStream(requestId)
    }

    /**
     * Called once the proxied call is done with this request, however it ended. Idempotent. A request
     * that is still streaming is cancelled like [fail]; otherwise its consume coroutine would wait for
     * a reader forever and, as a child of the call, keep the call from completing.
     */
    fun release() {
        // Only http.end closes the body without a cause; finish may just not have run yet.
        if (responseBodyChannel.isClosedForWrite && responseBodyChannel.closedCause == null) finish()
        else fail(Exception("The call ended before the response was delivered"))
    }

    private suspend fun consume() {
        try {
            inbox.forEach { inbound ->
                when (inbound) {
                    is Inbound.Body -> {
                        responseBodyChannel.writeFully(inbound.bytes)
                        responseBodyChannel.flush()
                        responseBodyCredit.onConsumed(inbound.bytes.size)
                    }

                    is Inbound.Control -> when (val message = inbound.message) {
                        is ClientMessage.RequestResolved ->
                            _snapshot.update { it.copy(serviceName = message.service) }

                        is ClientMessage.Timeout -> throw TimeoutException()
                        is ClientMessage.ServerNotRuning -> throw ServerNotRunningException()

                        is ClientMessage.UnexpectedError -> {
                            _snapshot.update {
                                it.copy(
                                    error = it.error ?: message.message,
                                    checkpoints = message.checkpoints,
                                )
                            }
                            throw UnexpectedTunnelException(message.message, message.checkpoints)
                        }

                        is ClientMessage.HttpResponse -> onResponse(message)

                        is ClientMessage.HttpEnd -> {
                            responseBodyChannel.flushAndClose()
                            finish()
                        }

                        else -> {}
                    }
                }
            }
        } catch (e: CancellationException) {
            fail(e)
            throw e
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun onResponse(message: ClientMessage.HttpResponse) {
        val headers = message.headers
            .map { it.split(": ", limit = 2) }
            .filter { it.size == 2 }
            .groupBy({ it[0] }, { it[1] })
        _snapshot.update {
            it.copy(
                responseStartedAt = System.currentTimeMillis(),
                statusCode = message.statusCode,
                responseHeaders = headers,
            )
        }
        response.complete(
            TunnelResponse(
                status = HttpStatusCode.fromValue(message.statusCode),
                headers = headers,
                body = responseBodyChannel,
            )
        )
    }

    private fun finish() {
        _snapshot.update { it.copy(completedAt = it.completedAt ?: System.currentTimeMillis()) }
        connection.release(requestId)
        inbox.close()
    }

    companion object {
        /** How far a browser may fall behind the tunnel host before its response is aborted. */
        private const val MAX_BUFFERED_RESPONSE_BYTES = 32L * 1024 * 1024
    }
}

/**
 * The live handle for a proxied WebSocket connection. Every frame passes through here in both
 * directions ([send] browser→dev-server, [onClientMessage] dev-server→browser), so this is also the
 * capture point for the inspector: each frame is appended to the frame log and counted on [snapshot].
 */
class WsBridge internal constructor(
    initial: TunnelRequestRecord,
    private val connection: TunnelInstance,
) : MessageSink, TrackedRequest {

    override val requestId: RequestId = initial.requestId

    private val _snapshot = MutableStateFlow(initial)
    override val snapshot: StateFlow<TunnelRequestRecord> = _snapshot

    /** A frame for the browser, with the flow control bytes it counted for. */
    private class Incoming(val frame: Frame, val flowBytes: Int)

    // The browser's pace only affects this queue; see TunnelFlowControl for what keeps it short.
    private val incomingFrames = StreamQueue<Incoming>(MAX_BUFFERED_INCOMING_BYTES) { it.flowBytes }
    private val incomingCredit = connection.flow.streamCredit(requestId)

    private val opened = CompletableDeferred<List<String>>()

    /**
     * Whether the tunnel host already knows this connection is closing, either because the browser's
     * Close frame was relayed or because the host itself closed it. Guards [relayClientGone] so an
     * abort never produces a second close.
     */
    private val closeRelayed = AtomicBoolean(false)

    /** Suspends until the client confirms the upstream socket is open; returns the 101 response header lines. */
    suspend fun awaitOpened(): List<String> = opened.await()

    private val frameLock = Any()
    private val _frames = mutableListOf<WsFrameRecord>()
    private val _frameEvents = MutableSharedFlow<WsFrameRecord>(extraBufferCapacity = 256)

    /** New frames as they are captured. Combine with [framesSnapshot] for a gap-free replay-then-live view. */
    val frameEvents: SharedFlow<WsFrameRecord> = _frameEvents

    fun framesSnapshot(): List<WsFrameRecord> = synchronized(frameLock) { _frames.toList() }

    /** Hands the dev server's frames to [block] in order, until the connection closes. */
    suspend fun relayIncoming(block: suspend (Frame) -> Unit) {
        incomingFrames.forEach {
            block(it.frame)
            incomingCredit.onConsumed(it.flowBytes)
        }
    }

    private fun enqueueIncoming(frame: Frame, flowBytes: Int) {
        if (incomingFrames.offer(Incoming(frame, flowBytes))) return
        _snapshot.update {
            it.copy(error = it.error ?: "The browser did not keep up with the WebSocket; more than " +
                "${MAX_BUFFERED_INCOMING_BYTES / (1024 * 1024)} MiB were waiting to be delivered")
        }
        // Ends the relay to the browser, which then closes the connection on both sides.
        incomingFrames.cancel()
        close()
    }

    /** Buffer for a fragmented binary message from the dev server; see [onWsBinary]. */
    private var pendingBinary: ByteArrayOutputStream? = null

    fun markEstablished(responseHeaderLines: List<String>) {
        val headers = responseHeaderLines
            .map { it.split(": ", limit = 2) }
            .filter { it.size == 2 }
            .groupBy({ it[0] }, { it[1] })
        _snapshot.update {
            it.copy(
                statusCode = 101,
                responseHeaders = headers,
                sentToTunnelAt = it.sentToTunnelAt ?: System.currentTimeMillis(),
                responseStartedAt = it.responseStartedAt ?: System.currentTimeMillis(),
            )
        }
    }

    private fun record(
        direction: WsFrameDirection,
        opcode: WsFrameOpcode,
        text: String?,
        binaryBase64: String?,
        size: Int,
        closeCode: Int? = null,
        closeReason: String? = null,
    ) {
        val frame = synchronized(frameLock) {
            if (_frames.size >= MAX_FRAMES) return
            WsFrameRecord(
                sequence = _frames.size,
                direction = direction,
                opcode = opcode,
                text = text,
                binaryBase64 = binaryBase64,
                size = size,
                timestamp = System.currentTimeMillis(),
                closeCode = closeCode,
                closeReason = closeReason,
            ).also { _frames.add(it) }
        }
        _snapshot.update {
            when (direction) {
                WsFrameDirection.CLIENT_TO_SERVER -> it.copy(wsFramesSent = it.wsFramesSent + 1)
                WsFrameDirection.SERVER_TO_CLIENT -> it.copy(wsFramesReceived = it.wsFramesReceived + 1)
            }
        }
        _frameEvents.tryEmit(frame)
    }

    /** Browser → dev server. Frames for a connection the tunnel host already closed are dropped. */
    suspend fun send(frame: Frame) {
        try {
            relay(frame)
        } catch (_: StreamCancelledException) {
        }
    }

    private suspend fun relay(frame: Frame) {
        when (frame) {
            is Frame.Text -> {
                val text = frame.readText()
                record(WsFrameDirection.CLIENT_TO_SERVER, WsFrameOpcode.TEXT, text, null, text.encodeToByteArray().size)
                connection.flow.awaitSend(requestId, text.length)
                connection.send(ServerMessage.WsText(requestId, text))
            }

            is Frame.Binary -> {
                val bytes = frame.readBytes()
                // Base64 here is only for the stored inspector record (its column is text); the frame
                // itself goes to the tunnel as raw bytes.
                record(WsFrameDirection.CLIENT_TO_SERVER, WsFrameOpcode.BINARY, null, Base64.encode(bytes), bytes.size)
                connection.sendBinary(requestId, bytes, TunnelFrame.webSocketFlags(frame.fin))
            }

            is Frame.Close -> {
                val reason = frame.readReason()
                val code = reason?.code?.toInt() ?: 1000
                val message = reason?.message ?: ""
                closeRelayed.set(true)
                record(WsFrameDirection.CLIENT_TO_SERVER, WsFrameOpcode.CLOSE, null, null, 0, code, message)
                connection.send(ServerMessage.WsClose(requestId, code, message))
            }

            else -> {}
        }
    }

    /**
     * Tells the tunnel host that the browser side is gone after a hard abort — a TCP reset, a closed
     * tab or a ping timeout, i.e. every path where the browser never sends a Close frame.
     *
     * A close message is the only signal the host listens for, so without this its upstream WebSocket
     * to the local dev server would stay open for the rest of the tunnel's lifetime and its frames
     * would be routed to a request id that no longer has a sink. No-op once a close was relayed.
     */
    suspend fun relayClientGone() {
        if (!closeRelayed.compareAndSet(false, true)) return
        record(WsFrameDirection.CLIENT_TO_SERVER, WsFrameOpcode.CLOSE, null, null, 0, GOING_AWAY, CLIENT_GONE_REASON)
        try {
            connection.send(ServerMessage.WsClose(requestId, GOING_AWAY, CLIENT_GONE_REASON))
        } catch (_: Exception) {
            // The tunnel itself is already gone; the host will tear the upstream down on its own.
        }
    }

    /** Dev server → browser. */
    override fun onClientMessage(message: ClientMessage) {
        when (message) {
            is ClientMessage.WsOpened -> opened.complete(message.headers)

            is ClientMessage.WsText -> {
                record(WsFrameDirection.SERVER_TO_CLIENT, WsFrameOpcode.TEXT, message.text, null, message.text.encodeToByteArray().size)
                enqueueIncoming(Frame.Text(message.text), message.text.length)
            }

            is ClientMessage.WsClose -> {
                // The host closed it itself, so it needs no close back from us.
                closeRelayed.set(true)
                record(WsFrameDirection.SERVER_TO_CLIENT, WsFrameOpcode.CLOSE, null, null, 0, message.code, message.reason)
                // A close before the open handshake completed means the upstream refused the connection;
                // surface its reason so the proxy can report why instead of a generic failure.
                if (!opened.isCompleted) {
                    opened.completeExceptionally(
                        TunnelClosedException("Upstream refused WebSocket (${message.code}): ${message.reason}")
                    )
                }
                // Truncated because the reason may be a whole engine error message; see
                // toCloseReasonMessage. The full text still reaches the browser through the
                // TunnelClosedException above when the handshake never completed.
                enqueueIncoming(Frame.Close(CloseReason(message.code.toShort(), message.reason.toCloseReasonMessage())), 0)
                close()
            }

            else -> {}
        }
    }

    /**
     * Dev server → browser: a raw WebSocket binary frame.
     *
     * Fragments (`fin = false`) are buffered until the FIN arrives and then relayed as one message.
     * Forwarding them one by one would be wrong on the wire: ktor writes every [Frame.Binary] with
     * the BINARY opcode, never a continuation, so the browser would see a second message start
     * mid-message and fail the connection. Reassembling here also keeps the inspector timeline at one
     * record per message.
     */
    override fun onWsBinary(bytes: ByteArray, fin: Boolean) {
        // Called only from the tunnel's single reader loop, so the buffer needs no synchronization.
        if (!fin) {
            pendingBinary = (pendingBinary ?: ByteArrayOutputStream()).apply { write(bytes) }
            // Credited right away: a message larger than the window would otherwise never complete.
            incomingCredit.onConsumed(bytes.size)
            return
        }
        val message = pendingBinary?.let { buffer ->
            buffer.write(bytes)
            pendingBinary = null
            buffer.toByteArray()
        } ?: bytes

        // Base64 only for the stored inspector record; the frame relays to the browser as raw bytes.
        record(WsFrameDirection.SERVER_TO_CLIENT, WsFrameOpcode.BINARY, null, Base64.encode(message), message.size)
        // The earlier fragments were credited as they arrived.
        enqueueIncoming(Frame.Binary(true, message), bytes.size)
    }

    override fun onClosed(cause: Throwable?) {
        if (cause != null) _snapshot.update { it.copy(error = it.error ?: cause.message) }
        close()
    }

    fun close() {
        if (!opened.isCompleted) opened.completeExceptionally(TunnelClosedException())
        _snapshot.update { it.copy(completedAt = it.completedAt ?: System.currentTimeMillis()) }
        incomingFrames.close()
        connection.release(requestId)
    }

    companion object {
        /** Safety cap on how many frames a single connection retains for the inspector. */
        private const val MAX_FRAMES = 2000

        /** How far a browser may fall behind the dev server before its WebSocket is closed. */
        private const val MAX_BUFFERED_INCOMING_BYTES = 32L * 1024 * 1024

        /** RFC 6455 close code for "the endpoint is going away", used when the browser aborted. */
        private const val GOING_AWAY = 1001
        private const val CLIENT_GONE_REASON = "Client disconnected without a close frame"
    }
}

data class TunnelResponse(
    val status: HttpStatusCode,
    val headers: Map<String, List<String>>,
    val body: ByteReadChannel?,
)

class TimeoutException : Exception("Request timed out")
class ServerNotRunningException : Exception("Service not running")
class TunnelClosedException(message: String? = null) : Exception(message ?: "Tunnel connection closed")

/** The tunnel host reported an unexpected error, carrying the checkpoints the request reached. */
class UnexpectedTunnelException(
    message: String,
    val checkpoints: List<TunnelCheckpoint>,
) : Exception(message)

private fun Map<String, List<String>>.toHeaderLines(): List<String> =
    flatMap { (key, values) -> values.map { "$key: $it" } }
