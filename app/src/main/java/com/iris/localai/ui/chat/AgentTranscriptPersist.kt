package com.iris.localai.ui.chat

import android.content.Context
import com.iris.localai.engine.PromptMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 3.7.204：把智能体上一轮完整的内部 transcript 持久化到应用私有目录，进程退出/重进后还能继续。
 *
 * 以前 [ChatViewModel.agentTranscript] 只存在内存里：退出重进 App 后不仅上下文胶囊从实测值掉回
 * 保存聊天的估算值（例如 12k → ≈1.8k），下一轮也只剩原始任务和步骤摘要，模型必须重新读文件。
 * 这里只保存文字消息（不保存截图二进制/图片路径，避免重启后引用失效），并在恢复前由调用方校验
 * 会话最后一条消息仍然是这份 transcript 对应的 assistant 回复。
 */
internal object AgentTranscriptPersist {
    private const val VERSION = 1
    private const val MAX_KEPT = 8
    private const val DIR = "agent-transcripts"
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class Msg(val role: String, val content: String)

    @Serializable
    data class Saved(
        val v: Int = VERSION,
        val convId: String = "",
        val anchorId: String = "",
        val anchorText: String = "",
        val usedTokens: Int = 0,
        val contextTokens: Int = 0,
        val savedAt: Long = 0,
        val messages: List<Msg> = emptyList(),
    )

    internal data class Loaded(
        val transcript: ChatViewModel.AgentTranscript,
        val usedTokens: Int,
        val contextTokens: Int,
        val savedAt: Long,
    )

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }

    private fun safeName(convId: String): String =
        convId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "conversation" }

    private fun fileOf(ctx: Context, convId: String): File = File(dir(ctx), safeName(convId) + ".json")

    /** 纯函数：把内存里的 transcript 转换成可落盘结构。 */
    fun encode(
        transcript: ChatViewModel.AgentTranscript,
        usedTokens: Int,
        contextTokens: Int,
        savedAt: Long,
    ): Saved = Saved(
        v = VERSION,
        convId = transcript.convId,
        anchorId = transcript.anchorId,
        anchorText = transcript.anchorText,
        usedTokens = usedTokens.coerceAtLeast(0),
        contextTokens = contextTokens.coerceAtLeast(0),
        savedAt = savedAt,
        messages = transcript.messages.mapNotNull { m ->
            val role = m.role.takeIf { it == PromptMessage.SYSTEM || it == PromptMessage.USER || it == PromptMessage.ASSISTANT }
                ?: return@mapNotNull null
            Msg(role, m.content)
        },
    )

    fun toTranscript(saved: Saved): ChatViewModel.AgentTranscript? {
        if (saved.v != VERSION || saved.convId.isBlank() || saved.anchorId.isBlank()) return null
        val msgs = saved.messages.map { PromptMessage(it.role, it.content) }
        if (msgs.isEmpty()) return null
        return ChatViewModel.AgentTranscript(saved.convId, saved.anchorId, saved.anchorText, msgs)
    }

    /** 校验这份持久化记录是否仍对应当前会话最后一条 assistant 回复；对不上就丢弃。 */
    fun matchesAnchor(anchorId: String, anchorText: String, lastAssistantId: String?, lastAssistantText: String?): Boolean =
        anchorId.isNotBlank() && anchorId == lastAssistantId &&
            anchorText.trim() == lastAssistantText?.trim().orEmpty()

    fun save(
        ctx: Context,
        transcript: ChatViewModel.AgentTranscript,
        usedTokens: Int,
        contextTokens: Int,
        now: Long = System.currentTimeMillis(),
    ): Boolean = runCatching {
        val saved = encode(transcript, usedTokens, contextTokens, now)
        val text = json.encodeToString(Saved.serializer(), saved)
        if (text.length > 3_000_000) return false
        val dir = dir(ctx)
        val dest = fileOf(ctx, transcript.convId)
        val tmp = File(dir, dest.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(dest)) {
            dest.writeText(text)
            tmp.delete()
        }
        // 只保留最近的几份，避免长期使用后私有目录无限增长。
        runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != dest.name }
                ?.sortedByDescending { it.lastModified() }
                ?.drop((MAX_KEPT - 1).coerceAtLeast(0))
                ?.forEach { it.delete() }
        }
        true
    }.getOrDefault(false)

    fun load(ctx: Context, convId: String): Loaded? = runCatching {
        val f = fileOf(ctx, convId)
        if (!f.isFile) return null
        val saved = json.decodeFromString(Saved.serializer(), f.readText())
        if (saved.convId != convId) return null
        val t = toTranscript(saved) ?: return null
        Loaded(t, saved.usedTokens, saved.contextTokens, saved.savedAt)
    }.getOrNull()

    fun remove(ctx: Context, convId: String) {
        runCatching {
            val f = fileOf(ctx, convId)
            f.delete()
            File(f.parentFile, f.name + ".tmp").delete()
        }
    }

    fun clearAll(ctx: Context) {
        runCatching { dir(ctx).listFiles()?.forEach { it.delete() } }
    }
}
