package com.iris.localai.videogen

import java.util.Locale

/**
 * 3.7.122: MiniMax H3 的结构化提示词（移植自 Nightmare H3Prompt）。
 * H3 训练在六段式结构化提示词上；普通一句话也包装成带 soundscape / music 段落的格式，
 * 否则音乐容易乱入、人声发木。自带 subject_definitions: 或官方 integrated_multimodal_description:
 * 的提示词原样保留（前者会同步更新时长）。
 */
object H3Prompt {
    private val LASTS = Regex("""The target video lasts [0-9]+(\.[0-9]+)? seconds\.""")
    private const val OFFICIAL = "integrated_multimodal_description:"

    fun build(prompt: String, frames: Int, fps: Int = 24, reference: Boolean = false): String {
        val text = prompt.trim()
        val lasts = "The target video lasts " + String.format(Locale.ROOT, "%.2f", frames.toDouble() / fps) + " seconds."
        if ("subject_definitions:" in text) return if (LASTS.containsMatchIn(text)) text.replace(LASTS, lasts) else text
        if (OFFICIAL in text) return text
        val scene = sentence(text)
        return listOf(
            "subject_definitions:\nN/A - no speaking character is defined.",
            (if (reference) "summary:\nReference to video with audio: the subject of Picture 1 in a new scene. One continuous shot, no cut."
            else "summary:\nText to video with audio. One continuous shot, no cut.") + (if (scene.isNotEmpty()) " $scene" else ""),
            if (reference) "retention_analysis:\nPicture 1: keep the subject's identity, face, hair, clothing and colours exactly."
            else "retention_analysis:\nN/A - no reference images, video or audio are supplied; everything is generated.",
            "detailed_description:\n$lasts\n[Shot 1] $scene".trimEnd(),
            "overall_soundscape:\nDiegetic sound only: the natural sound of the scene.",
            "non_diegetic_music:\nN/A - no score, no soundtrack, no musical arrangement at any point.",
        ).joinToString("\n\n")
    }

    private fun sentence(s: String): String {
        val t = s.trim().replace(Regex("\\s+"), " ")
        if (t.isEmpty()) return t
        return if (t.last() in ".!?。！？") t else "$t."
    }
}