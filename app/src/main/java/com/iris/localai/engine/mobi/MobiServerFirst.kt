package com.iris.localai.engine.mobi

import com.iris.localai.engine.StopReason
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 3.7.82: 官方 MobiInfer App 在 Qwen4 NPU MoE 上的默认路径 —— 通过进程内 loopback
 * `/v1/chat/completions` 发完整的 system/history/current messages，让 llama-server 的
 * server_context 自己做 chat template 和 **最长公共前缀 KV 复用**。
 *
 * 旧的 legacy JNI 路径在历史变化（agent 工具轮、压缩、系统提示变化）时只能
 * restoreHistory()，native 会强制 cache_prompt=false 整段重算；官方 server-first
 * 每次只补新增 token，所以更快也更凉。
 */
internal object MobiServerFirst {
    private const val PATH_CHAT = "/v1/chat/completions"
    private const val CONNECT_TIMEOUT_MS = 3_000
    // 3.7.212：大上下文 prefill 可能超过 5 分钟，这里给到 30 分钟；真正的卡死由 EngineManager 的预填充看门狗负责。
    private const val READ_TIMEOUT_MS = 1_800_000

    data class Msg(val role: String, val content: String, val imageDataUris: List<String> = emptyList())

    /**
     * 3.7.175：官方 v0.5.13 的 Shared MoE prefill 内存保护错误。按官方 isRecoverableClientError 的口径，
     * 只有「可用 < 保留 + 本轮分块」且三项数值齐全时才是瞬时可恢复，模型保持加载，重试即可。
     */
    data class PrefillMemory(
        val availableMiB: Int?,
        val reserveMiB: Int?,
        val chunkMiB: Int?,
        val requiredSlots: Int = 0,
    ) {
        val neededMiB: Int? get() = if (reserveMiB != null && chunkMiB != null) reserveMiB + chunkMiB else null
        val recoverable: Boolean get() = availableMiB != null && neededMiB != null && availableMiB < neededMiB!!

        /** 给界面的中文短提示，不把整段 503 JSON 直接甩给用户。 */
        fun userMessage(): String = if (availableMiB != null && reserveMiB != null && chunkMiB != null) {
            "可用内存不足（MoE 预填充安全下限 ${reserveMiB} MiB + 本轮 ${chunkMiB} MiB，当前仅 ${availableMiB} MiB），请关闭后台应用或内置网页后重试。"
        } else {
            "手机可用内存不足，请关闭后台应用或内置网页后重试。"
        }
    }

    private fun optIntOrNull(o: JSONObject, key: String): Int? =
        if (o.has(key) && !o.isNull(key)) o.optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null

    /** 宽容解析 JSON：错误文本可能带 `HTTP 503: ` / `server error: ` 前缀，或尾部追加 `([soc=...] llama_decode...)` 诊断。 */
    private fun parseJsonTolerant(raw: String): JSONObject? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        runCatching { JSONObject(s) }.getOrNull()?.let { return it }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(s.substring(start, end + 1)) }.getOrNull()
    }

    /** 从 `HTTP 503: {"type":"moe_prefill_allocation_error",...}` 或 SSE error body 中解析内存字段。 */
    fun parsePrefillMemoryError(error: String?): PrefillMemory? {
        val root = parseJsonTolerant(error ?: return null) ?: return null
        val details = root.optJSONObject("error") ?: root
        if (details.optString("type") != "moe_prefill_allocation_error") return null
        return PrefillMemory(
            availableMiB = optIntOrNull(details, "available_mib"),
            reserveMiB = optIntOrNull(details, "reserve_mib"),
            chunkMiB = optIntOrNull(details, "chunk_mib"),
            requiredSlots = optIntOrNull(details, "required_slots") ?: 0,
        )
    }

    data class Result(
        val ok: Boolean,
        val error: String? = null,
        val beforeFirstPiece: Boolean = true,
        val reason: StopReason = StopReason.END,
        val promptTokens: Int = 0,
        val promptMs: Long = 0,
        val generatedTokens: Int = 0,
        val decodeMs: Long = 0,
        val cacheN: Int = 0,
        val draftN: Int = 0,
        val draftAccepted: Int = 0,
        val answer: String = "",
    )

    private fun optStr(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return ""
        return o.optString(key, "")
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 16)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format(Locale.US, "\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun num(v: Float): String = String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }

    fun buildRequest(
        modelId: String,
        messages: List<Msg>,
        maxNew: Int,
        temperature: Float,
        enableThinking: Boolean,
    ): String {
        val sb = StringBuilder(512)
        sb.append('{')
        sb.append("\"model\":").append(jsonString(modelId))
        sb.append(",\"stream\":true,\"mobi_progress\":true")
        sb.append(",\"stream_options\":{\"include_usage\":true}")
        sb.append(",\"messages\":[")
        messages.forEachIndexed { i, m ->
            if (i > 0) sb.append(',')
            sb.append("{\"role\":").append(jsonString(m.role))
            if (m.imageDataUris.isEmpty()) {
                sb.append(",\"content\":").append(jsonString(m.content)).append('}')
            } else {
                // 官方 MobiInfer v0.5.13 Local API 多模态格式：content 数组里 image_url 为 base64 data URI。
                sb.append(",\"content\":[")
                var part = 0
                for (uri in m.imageDataUris) {
                    if (part++ > 0) sb.append(',')
                    sb.append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(jsonString(uri)).append("}}")
                }
                if (m.content.isNotEmpty() || part == 0) {
                    if (part > 0) sb.append(',')
                    sb.append("{\"type\":\"text\",\"text\":").append(jsonString(m.content)).append('}')
                }
                sb.append("]}") 
            }
        }
        sb.append(']')
        if (maxNew > 0) sb.append(",\"max_tokens\":").append(maxNew)
        sb.append(",\"chat_template_kwargs\":{\"enable_thinking\":").append(if (enableThinking) "true" else "false").append('}')
        val t = temperature.coerceIn(0f, 1.5f)
        if (t <= 0f) {
            sb.append(",\"temperature\":0,\"top_k\":1,\"top_p\":1,\"repeat_penalty\":1,\"seed\":42")
        } else {
            sb.append(",\"temperature\":").append(num(t))
            sb.append(",\"top_k\":40,\"top_p\":0.95,\"repeat_penalty\":1.1")
        }
        sb.append('}')
        return sb.toString()
    }

    /**
     * Blocking SSE call (runs on MobiInferService's single worker thread). `register` exposes the
     * active connection so MobiCore.cancel() can disconnect it immediately.
     */
    fun stream(
        port: Int,
        token: String,
        modelId: String,
        messages: List<Msg>,
        maxNew: Int,
        temperature: Float,
        enableThinking: Boolean,
        register: (HttpURLConnection?) -> Unit,
        isCancelled: () -> Boolean,
        emit: (String) -> Unit,
    ): Result {
        val started = System.currentTimeMillis()
        var firstPieceAt = 0L
        var contentBuf = StringBuilder()
        var reasoningStarted = false
        var reasoningClosed = false
        var emittedAny = false
        var finishReason: String? = null
        var promptN = 0
        var promptMs = 0.0
        var predictedN = 0
        var predictedMs = 0.0
        var cacheN = 0
        var draftN = 0
        var draftAccepted = 0
        var usagePrompt = 0
        var usageCompletion = 0

        val body = buildRequest(modelId, messages, maxNew, temperature, enableThinking)
            .toByteArray(StandardCharsets.UTF_8)
        val conn = (URL("http", "127.0.0.1", port, PATH_CHAT).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("X-MobiInfer-Client", "app")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
        }
        register(conn)
        try {
            conn.outputStream.use { out ->
                out.write(body)
                out.flush()
            }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                if (isCancelled()) {
                    return Result(ok = false, error = "cancelled", beforeFirstPiece = !emittedAny,
                        reason = StopReason.CANCELLED, generatedTokens = contentBuf.length, answer = contentBuf.toString())
                }
                throw e
            }
            if (code != HttpURLConnection.HTTP_OK) {
                val errText = runCatching {
                    (conn.errorStream ?: conn.inputStream)?.use { it.readBytes().decodeToString().take(2048) }.orEmpty()
                }.getOrDefault("")
                return Result(ok = false, error = "HTTP $code: ${errText.trim()}", beforeFirstPiece = true)
            }
            val reader = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8), 8192)
            val data = StringBuilder()
            var eventType: String? = null
            var done = false

            fun handlePayload(raw: String) {
                val payload = raw.trim()
                if (payload.isEmpty()) return
                if (payload == "[DONE]") {
                    done = true
                    return
                }
                val root = parseJsonTolerant(payload) ?: return
                // 3.7.176：保留完整错误 JSON（type / available_mib / reserve_mib / chunk_mib 等），
                // 不再只取 message 丢掉 moe_prefill_allocation_error 的判定字段，供 3.7.175 的重试与中文提示使用。
                if (root.has("error")) throw IOException("server error: $payload")
                if (eventType == "error" && (root.has("message") || root.has("code"))) {
                    throw IOException("server error: $payload")
                }
                root.optJSONObject("timings")?.let { t ->
                    promptN = t.optInt("prompt_n", promptN)
                    promptMs = t.optDouble("prompt_ms", promptMs).takeIf { it.isFinite() } ?: promptMs
                    predictedN = t.optInt("predicted_n", predictedN)
                    predictedMs = t.optDouble("predicted_ms", predictedMs).takeIf { it.isFinite() } ?: predictedMs
                    cacheN = t.optInt("cache_n", cacheN)
                    draftN = t.optInt("draft_n", draftN)
                    draftAccepted = t.optInt("draft_n_accepted", draftAccepted)
                }
                root.optJSONObject("usage")?.let { u ->
                    usagePrompt = u.optInt("prompt_tokens", usagePrompt)
                    usageCompletion = u.optInt("completion_tokens", usageCompletion)
                }
                val choices = root.optJSONArray("choices") ?: return
                val choice = choices.optJSONObject(0) ?: return
                val fr = optStr(choice, "finish_reason")
                if (fr.isNotEmpty() && fr != "null") finishReason = fr
                val delta = choice.optJSONObject("delta") ?: return
                val reasoning = optStr(delta, "reasoning_content")
                    .ifEmpty { optStr(delta, "reasoning") }
                    .ifEmpty { optStr(delta, "thinking") }
                val content = optStr(delta, "content")
                // 思考开着但模型直接给正文（没有 reasoning 通道）：先显式闭合思考块，
                // 否则 UI 的 expectThinking 会把这段短正文当成未闭合的思考藏起来。
                if (enableThinking && reasoning.isEmpty() && content.isNotEmpty() && !reasoningStarted) {
                    reasoningStarted = true
                    reasoningClosed = true
                    firstPieceAt = if (firstPieceAt == 0L) System.currentTimeMillis() else firstPieceAt
                    emittedAny = true
                    emit("<think>\n</think>\n\n")
                }
                if (reasoning.isNotEmpty()) {
                    if (firstPieceAt == 0L) firstPieceAt = System.currentTimeMillis()
                    emittedAny = true
                    if (!reasoningStarted) {
                        reasoningStarted = true
                        emit("<think>\n$reasoning")
                    } else emit(reasoning)
                }
                if (content.isNotEmpty()) {
                    if (firstPieceAt == 0L) firstPieceAt = System.currentTimeMillis()
                    emittedAny = true
                    if (reasoningStarted && !reasoningClosed) {
                        reasoningClosed = true
                        emit("\n</think>\n\n")
                    }
                    contentBuf.append(content)
                    emit(content)
                }
            }

            while (!done) {
                if (isCancelled()) {
                    // 3.7.132：取消时如果服务端还没发最终 timings，不能拿字符数冒充 token 数，
                    // 也不能把没有计时的 decodeMs=0 混进多回合平均；只上报真实 timings。
                    val timed = predictedN > 0 && predictedMs > 0
                    return Result(ok = false, error = "cancelled", beforeFirstPiece = !emittedAny,
                        reason = StopReason.CANCELLED, promptTokens = promptN, promptMs = promptMs.toLong(),
                        generatedTokens = if (timed) predictedN else 0,
                        decodeMs = if (timed) predictedMs.toLong() else 0L,
                        cacheN = cacheN, draftN = draftN, draftAccepted = draftAccepted,
                        answer = contentBuf.toString())
                }
                val line = reader.readLine() ?: break
                if (line.isEmpty()) {
                    if (data.isNotEmpty()) {
                        val raw = data.toString(); data.setLength(0)
                        val et = eventType; eventType = null
                        if (et == "error") {
                            // 3.7.176：SSE error 保留完整 data，避免丢弃 type/available_mib 等字段。
                            throw IOException("server error: ${raw.trim()}")
                        }
                        handlePayload(raw)
                    }
                    continue
                }
                if (line.startsWith(":")) continue
                if (line.startsWith("event:")) { eventType = line.substring(6).trim(); continue }
                if (line.startsWith("data:")) {
                    val v = if (line.length > 5 && line[5] == ' ') line.substring(6) else line.substring(5)
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(v)
                }
            }
            if (!done && data.isNotEmpty()) {
                if (eventType == "error") throw IOException("server error: ${data.toString().trim()}")
                handlePayload(data.toString())
            }
            val now = System.currentTimeMillis()
            val wall = (now - started).coerceAtLeast(1)
            val first = firstPieceAt.takeIf { it > 0 } ?: now
            val pTok = promptN.takeIf { it > 0 } ?: usagePrompt
            val pMs = promptMs.toLong().takeIf { it > 0 } ?: (first - started).coerceAtLeast(1)
            val gTok = predictedN.takeIf { it > 0 } ?: usageCompletion.takeIf { it > 0 } ?: contentBuf.length
            val dMs = predictedMs.toLong().takeIf { it > 0 }
                ?: (now - (firstPieceAt.takeIf { it > 0 } ?: started)).coerceAtLeast(1)
            if (reasoningStarted && !reasoningClosed) {
                reasoningClosed = true
                emit("\n</think>\n\n")
            }
            if (isCancelled()) {
                val timed = predictedN > 0 && predictedMs > 0
                return Result(ok = false, error = "cancelled", beforeFirstPiece = !emittedAny,
                    reason = StopReason.CANCELLED, promptTokens = pTok, promptMs = pMs,
                    generatedTokens = if (timed) predictedN else 0,
                    decodeMs = if (timed) predictedMs.toLong() else 0L,
                    cacheN = cacheN, draftN = draftN,
                    draftAccepted = draftAccepted, answer = contentBuf.toString())
            }
            if (!emittedAny) {
                // Nothing streamed at all (odd server/template). Let the caller fall back to legacy JNI.
                return Result(ok = false, error = "server-first produced no output (finish=$finishReason)",
                    beforeFirstPiece = true)
            }
            val reason = if (finishReason == "length" || (maxNew > 0 && gTok >= maxNew)) StopReason.MAX_TOKENS else StopReason.END
            return Result(
                ok = true, reason = reason, promptTokens = pTok, promptMs = pMs,
                generatedTokens = gTok.coerceAtLeast(1), decodeMs = dMs, cacheN = cacheN,
                draftN = draftN, draftAccepted = draftAccepted, answer = contentBuf.toString(),
            )
        } catch (e: IOException) {
            if (isCancelled()) {
                return Result(ok = false, error = "cancelled", beforeFirstPiece = !emittedAny,
                    reason = StopReason.CANCELLED, generatedTokens = contentBuf.length, answer = contentBuf.toString())
            }
            return Result(ok = false, error = e.message ?: e.javaClass.simpleName, beforeFirstPiece = !emittedAny)
        } catch (t: Throwable) {
            if (isCancelled()) {
                return Result(ok = false, error = "cancelled", beforeFirstPiece = !emittedAny,
                    reason = StopReason.CANCELLED, generatedTokens = contentBuf.length, answer = contentBuf.toString())
            }
            return Result(ok = false, error = t.message ?: t.javaClass.simpleName, beforeFirstPiece = !emittedAny)
        } finally {
            register(null)
            runCatching { conn.disconnect() }
        }
    }
}
