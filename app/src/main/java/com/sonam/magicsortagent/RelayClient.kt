package com.sonam.magicsortagent

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Telemetry/command relay client (v0.2). Talks to the Cloudflare Worker in
 * relay/worker.js so HAL can watch parsed state/frames and send whitelisted
 * commands (stop/pause/resume/retry-read/set-calibration/tap-pair) in near
 * real time during an active session.
 *
 * Guardrails: command whitelist enforced here AND in the worker; local STOP
 * always wins (commands are ignored once Sonam stops locally until he
 * presses Start again); relay can never tap boosters/ad/+bottle or spend
 * coins — tap-pair goes through the executor's normal identity checks.
 * Frames are sent only while the agent is running and the game is
 * foreground (enforced by Executor before calling sendFrame).
 *
 * RelayConfig (URL + bearer token) is generated at build time from
 * relay/.relay-secret.json (gitignored). Sideload-only: anyone with the APK
 * could extract the token — documented in README.
 */
object RelayClient {

    data class Command(val id: Long, val type: String, val params: JSONObject)

    @Volatile var connected: Boolean = false; private set
    @Volatile var lastOkMs: Long = 0; private set
    @Volatile var lastError: String = ""; private set
    /** Set by MainActivity/Executor; returns ack result string. */
    @Volatile var commandHandler: ((Command) -> String)? = null
    /** Local STOP latch: relay commands ignored until Sonam presses Start. */
    @Volatile var localStopLatch: Boolean = false

    private val eventQueue = LinkedBlockingQueue<JSONObject>(500)
    private val lastCommandId = AtomicLong(0)
    @Volatile private var started = false
    @Volatile private var lastFrameSentMs = 0L
    /** Set from MainActivity/service so every event stream proves
     *  which build is actually running (v0.59: Dec 30 crash had no
     *  version event, so installed-build was unknowable). */
    @Volatile var appVersion: String = "?"

    val enabled get() = RelayConfig.URL.isNotBlank() && RelayConfig.TOKEN.isNotBlank()

    fun start() {
        if (started || !enabled) return
        started = true
        Thread({ eventLoop() }, "relay-events").apply { isDaemon = true; start() }
        Thread({ pollLoop() }, "relay-commands").apply { isDaemon = true; start() }
        Log.i("MagicSortRelay", "relay client started -> ${RelayConfig.URL}")
        event("agent_version", "Magic Sort Agent v$appVersion relay started")
        Thread({ heartbeatLoop() }, "relay-heartbeat").apply { isDaemon = true; start() }
    }

    /** Queue a telemetry event (log line / state / status / stop reason). */
    fun event(type: String, message: String, data: JSONObject? = null) {
        if (!enabled) return
        val obj = JSONObject()
            .put("type", type)
            .put("ts", System.currentTimeMillis())
            .put("message", message.take(4000))
        if (data != null) obj.put("data", data)
        if (!eventQueue.offer(obj)) { eventQueue.poll(); eventQueue.offer(obj) }
    }

    /** Send a downscaled JPEG frame, throttled unless [force]. Caller must
     *  ensure agent running + game foreground. Cap ~400KB on the wire. */
    /** Takes ownership of [frame]: recycled here on every path
     *  (v0.59 — grabFrame copies are ~10MB and were leaked to GC). */
    fun sendFrame(frame: Bitmap, reason: String, force: Boolean = false) {
        if (!enabled) { frame.recycle(); return }
        val now = System.currentTimeMillis()
        val minGap = if (force) 1500L else LiveCalibration.frameEverySec * 1000
        if (now - lastFrameSentMs < minGap) { frame.recycle(); return }
        lastFrameSentMs = now
        Thread({
            try {
                val scale = 472f / frame.width
                val small = if (scale < 1f) Bitmap.createScaledBitmap(
                    frame, 472, (frame.height * scale).toInt(), true) else frame
                val baos = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 68, baos)
                if (small !== frame) small.recycle()
                val bytes = baos.toByteArray()
                if (bytes.size > 400_000) {
                    Log.w("MagicSortRelay", "frame too large ${bytes.size}, skipped"); return@Thread
                }
                postBytes("/frame", bytes, "image/jpeg",
                    mapOf("X-Frame-Reason" to reason.take(80)))
            } catch (e: Throwable) {
                noteError("frame: ${e.message}")
            } finally {
                frame.recycle()
            }
        }, "relay-frame").apply { isDaemon = true; start() }
    }

    fun statusLine(): String = when {
        !enabled -> "Relay: not configured in this build"
        connected -> "Relay: connected ✓ (HAL can watch/command)"
        else -> "Relay: connecting… ${lastError.take(60)}"
    }

    /** Synchronous best-effort crash report (process is dying; the
     *  async queue would never flush). Short timeouts, never throws. */
    fun postCrashSync(message: String) {
        if (!enabled) return
        try {
            val conn = open("/event", "POST")
            conn.connectTimeout = 3000; conn.readTimeout = 3000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val obj = JSONObject().put("type", "agent_crash")
                .put("ts", System.currentTimeMillis())
                .put("message", message.take(4000))
            conn.outputStream.use { it.write(obj.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (_: Throwable) { }
    }

    // ---------- internals ----------

    /** v0.59: 30s heartbeat with heap telemetry. A silent death
     *  (LMK/native kill, no crash handler) now leaves a last-known
     *  heap reading instead of nothing. */
    private fun heartbeatLoop() {
        while (true) {
            try {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576
                val maxMb = rt.maxMemory() / 1048576
                event("heartbeat",
                    "v$appVersion heap=${usedMb}MB/${maxMb}MB " +
                    "threads=${Thread.activeCount()} queue=${eventQueue.size} " +
                    "running=${AgentBus.running}")
            } catch (_: Throwable) { }
            Thread.sleep(30000)
        }
    }

    private fun noteError(e: String) {
        connected = false; lastError = e
        Log.w("MagicSortRelay", e)
    }

    private fun noteOk() {
        if (!connected) Log.i("MagicSortRelay", "relay connected")
        connected = true; lastOkMs = System.currentTimeMillis(); lastError = ""
    }

    private fun eventLoop() {
        while (true) {
            try {
                val obj = eventQueue.take()
                var attempts = 0
                while (attempts < 3) {
                    try {
                        postJson("/event", obj); noteOk(); break
                    } catch (e: Throwable) {
                        attempts++; noteError("event: ${e.message}")
                        Thread.sleep(2000L * attempts)
                    }
                }
            } catch (e: InterruptedException) { return }
        }
    }

    private fun pollLoop() {
        while (true) {
            try {
                val resp = getJson("/commands?since=${lastCommandId.get()}")
                noteOk()
                val cmds = resp.optJSONArray("commands")
                if (cmds != null) {
                    for (i in 0 until cmds.length()) {
                        val c = cmds.getJSONObject(i)
                        val cmd = Command(
                            c.getLong("id"), c.getString("type"),
                            c.optJSONObject("params") ?: JSONObject())
                        lastCommandId.set(maxOf(lastCommandId.get(), cmd.id))
                        handle(cmd)
                    }
                }
            } catch (e: Throwable) {
                noteError("poll: ${e.message}")
            }
            Thread.sleep(2000)
        }
    }

    private val WHITELIST = setOf(
        "stop", "pause", "resume", "retry-read", "set-calibration", "tap-pair")

    private fun handle(cmd: Command) {
        var result: String
        try {
            result = when {
                cmd.type !in WHITELIST -> "rejected: not whitelisted (${cmd.type})"
                localStopLatch && cmd.type != "stop" ->
                    "ignored: local STOP latch active (Sonam must press Start)"
                else -> commandHandler?.invoke(cmd) ?: "no handler registered"
            }
        } catch (e: Exception) {
            result = "error: ${e.message}"
        }
        Log.i("MagicSortRelay", "command ${cmd.id} ${cmd.type} -> $result")
        event("command-ack", "${cmd.type} -> $result",
            JSONObject().put("commandId", cmd.id).put("result", result))
        Thread({
            try {
                postJson("/commands/ack", JSONObject()
                    .put("id", cmd.id).put("result", result.take(500)))
            } catch (e: Exception) { noteError("ack: ${e.message}") }
        }, "relay-ack").apply { isDaemon = true; start() }
    }

    private fun open(path: String, method: String): HttpURLConnection {
        val conn = URL(RelayConfig.URL + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8000; conn.readTimeout = 12000
        conn.setRequestProperty("Authorization", "Bearer ${RelayConfig.TOKEN}")
        conn.setRequestProperty("User-Agent", "MagicSortAgent/0.3")
        return conn
    }

    private fun postJson(path: String, obj: JSONObject): JSONObject {
        val conn = open(path, "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(obj.toString().toByteArray(Charsets.UTF_8)) }
        return readJson(conn)
    }

    private fun postBytes(path: String, bytes: ByteArray, type: String,
                          headers: Map<String, String>): JSONObject {
        val conn = open(path, "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", type)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.outputStream.use { it.write(bytes) }
        return readJson(conn)
    }

    private fun getJson(path: String): JSONObject = readJson(open(path, "GET"))

    private fun readJson(conn: HttpURLConnection): JSONObject {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) throw RuntimeException("HTTP $code ${text.take(160)}")
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /** Base64 helper kept for debugging payloads (frame path uses raw JPEG). */
    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
