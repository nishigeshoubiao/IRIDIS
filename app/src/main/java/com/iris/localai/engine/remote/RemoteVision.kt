package com.iris.localai.engine.remote

import android.content.Context

/**
 * 3.7.48: 外部模型「能不能看图」的记忆——智能体决定要不要给浏览器工具附截图前先问它，
 * 免得把纯文本外部模型（DeepSeek 等）带上图片被服务端 400（NO_VISION）。
 *  - 带图请求成功过 → 能看；
 *  - 服务端明确说 NoVision（不支持图片输入）→ 不能看；
 *  - 还没试过 → 按模型名保守猜（常见多模态系列才算能看）。
 */
object RemoteVision {
    private const val PREFS = "iris_remote_vision"
    private val HINT = Regex(
        "(?i)(vision|[-_/. ]vl([-_/. ]|$)|qwen.*vl|glm-4v|internvl|minicpm-v|llava|pixtral|moondream|omni|gpt-4o|gpt-4\\.1|gpt-4\\.5|gpt-5|gemini|claude|gemma-?3|gemma-?4|step-1v|kimi.*vl|doubao.*(vision|1\\.5-vision))"
    )

    fun guess(model: String) = HINT.containsMatchIn(model)

    /** 模型 [modelKey]（= RemoteIds.fileName(providerId, modelName)）能不能看图。 */
    fun ok(ctx: Context, modelKey: String): Boolean {
        val p = runCatching { ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull()
            ?: return guess(modelKey)
        return when (p.getString(modelKey, null)) {
            "1" -> true
            "0" -> false
            else -> guess(modelKey)
        }
    }

    /** 记住一次真实结果：带图请求成功 [yes] = true；服务端回 NO_VISION → false。 */
    fun mark(ctx: Context, modelKey: String, yes: Boolean) {
        if (modelKey.isBlank()) return
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(modelKey, if (yes) "1" else "0").apply()
        }
    }
}
