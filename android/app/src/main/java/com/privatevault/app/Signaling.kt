package com.privatevault.app

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Signaling between two installs over Supabase Realtime Broadcast (Stage 5B,
// docs/PHASE5B_DESIGN.md Section 5). One private channel per session, joined
// with the user's bearer. Logs carry status words only.

class SignalingException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { NotAllowed, Unauthorized, Offline, Protocol, NotConfigured }
}

interface SignalingListener {
    fun onMessage(message: JSONObject)
    // The socket is gone; reason is a status word.
    fun onClosed(reason: String)
}

interface SignalingChannel {
    // False when the server refused the message (the insert policy) or the
    // socket is gone.
    fun send(message: JSONObject): Boolean
    fun leave()
}

interface SignalingService {
    // Joins the topic and blocks until the join reply or the timeout.
    fun join(session: Session, topic: String, listener: SignalingListener): SignalingChannel
}

object Topics {
    // pair:<smaller id>:<larger id>, string order of the two UUIDs.
    fun pair(a: String, b: String): String {
        val x = a.lowercase()
        val y = b.lowercase()
        return if (x < y) "pair:$x:$y" else "pair:$y:$x"
    }
}

// The Phoenix protocol as Realtime speaks it, over an OkHttp WebSocket. The
// only class of the app that uses OkHttp.
class RealtimeSignalingService(private val baseUrl: String, private val apiKey: String) : SignalingService {

    companion object {
        const val TAG = "PrivateVault"
        const val JOIN_WAIT_MS = 15_000L
        const val ACK_WAIT_MS = 5_000L
        const val HEARTBEAT_S = 25L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    override fun join(session: Session, topic: String, listener: SignalingListener): SignalingChannel {
        if (baseUrl.isEmpty() || apiKey.isEmpty()) throw SignalingException(SignalingException.Kind.NotConfigured, "signaling not configured")
        val wsUrl = baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
            "/realtime/v1/websocket?apikey=$apiKey&vsn=1.0.0"
        val channel = Channel("realtime:$topic", session.accessToken, listener)
        channel.open(client, wsUrl)
        return channel
    }

    private class Channel(private val topic: String, private val token: String, private val listener: SignalingListener) : SignalingChannel {
        private val refs = AtomicInteger(1)
        private val joined = CountDownLatch(1)
        @Volatile private var joinStatus = ""
        @Volatile private var joinReason = ""
        @Volatile private var socket: WebSocket? = null
        @Volatile private var closed = false
        private val acks = ConcurrentHashMap<String, CountDownLatch>()
        private val ackStatus = ConcurrentHashMap<String, String>()
        private val heartbeats: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pv-heartbeat") }

        fun open(client: OkHttpClient, url: String) {
            val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val join = JSONObject()
                        .put("topic", topic).put("event", "phx_join").put("ref", "1").put("join_ref", "1")
                        .put("payload", JSONObject()
                            .put("config", JSONObject()
                                .put("broadcast", JSONObject().put("ack", true).put("self", false))
                                .put("presence", JSONObject().put("enabled", false))
                                .put("private", true))
                            .put("access_token", token))
                    webSocket.send(join.toString())
                    heartbeats.scheduleWithFixedDelay({
                        webSocket.send(JSONObject().put("topic", "phoenix").put("event", "heartbeat")
                            .put("payload", JSONObject()).put("ref", refs.incrementAndGet().toString()).toString())
                    }, HEARTBEAT_S, HEARTBEAT_S, TimeUnit.SECONDS)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val m = try { JSONObject(text) } catch (e: JSONException) { return }
                    val event = m.optString("event")
                    val payload = m.optJSONObject("payload") ?: JSONObject()
                    when (event) {
                        "phx_reply" -> {
                            val ref = m.optString("ref")
                            val status = payload.optString("status")
                            if (ref == "1") {
                                joinStatus = status
                                joinReason = payload.optJSONObject("response")?.optString("reason", "") ?: ""
                                joined.countDown()
                            } else {
                                ackStatus[ref] = status
                                acks.remove(ref)?.countDown()
                            }
                        }
                        "broadcast" -> if (payload.optString("event") == "sig") payload.optJSONObject("payload")?.let { listener.onMessage(it) }
                        "phx_error", "phx_close" -> finish("channel $event")
                        "system" -> if (payload.optString("status") == "error") finish("system error")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    joinReason = "failure ${t.javaClass.simpleName}" + (response?.let { " http ${it.code}" } ?: "")
                    joined.countDown()
                    finish("socket failure")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    finish("socket closed $code")
                }
            })
            socket = ws
            if (!joined.await(JOIN_WAIT_MS, TimeUnit.MILLISECONDS)) {
                leave()
                throw SignalingException(SignalingException.Kind.Offline, "join timed out")
            }
            if (joinStatus != "ok") {
                val reason = joinReason
                leave()
                val kind = when {
                    reason.contains("Unauthorized", ignoreCase = true) || reason.contains("token", ignoreCase = true) -> SignalingException.Kind.Unauthorized
                    reason.contains("private", ignoreCase = true) || reason.contains("policy", ignoreCase = true) || reason.contains("authoriz", ignoreCase = true) -> SignalingException.Kind.NotAllowed
                    reason.startsWith("failure") -> SignalingException.Kind.Offline
                    joinStatus.isEmpty() -> SignalingException.Kind.Offline
                    else -> SignalingException.Kind.NotAllowed
                }
                // The reason word from the server names the policy or the token; no secrets.
                throw SignalingException(kind, "join refused: ${reason.take(80)}")
            }
            Log.i(TAG, "signaling: joined")
        }

        private fun finish(reason: String) {
            if (closed) return
            closed = true
            heartbeats.shutdownNow()
            for (l in acks.values) l.countDown()
            listener.onClosed(reason)
        }

        override fun send(message: JSONObject): Boolean {
            val ws = socket ?: return false
            if (closed) return false
            val ref = refs.incrementAndGet().toString()
            val latch = CountDownLatch(1)
            acks[ref] = latch
            val frame = JSONObject().put("topic", topic).put("event", "broadcast").put("ref", ref)
                .put("payload", JSONObject().put("type", "broadcast").put("event", "sig").put("payload", message))
            if (!ws.send(frame.toString())) {
                acks.remove(ref)
                return false
            }
            if (!latch.await(ACK_WAIT_MS, TimeUnit.MILLISECONDS)) {
                acks.remove(ref)
                return !closed
            }
            val status = ackStatus.remove(ref) ?: ""
            if (status != "ok") Log.i(TAG, "signaling: send refused")
            return status == "ok"
        }

        override fun leave() {
            val ws = socket
            if (ws != null && !closed) {
                ws.send(JSONObject().put("topic", topic).put("event", "phx_leave").put("payload", JSONObject())
                    .put("ref", refs.incrementAndGet().toString()).toString())
                ws.close(1000, "done")
            }
            closed = true
            heartbeats.shutdownNow()
        }
    }
}
