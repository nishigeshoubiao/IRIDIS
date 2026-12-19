package com.iris.localai.agent.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** 3.7.44: time-sense 的开关范围。 */
enum class TimeSenseMode(val key: String) {
    GLOBAL("GLOBAL"),
    CHARACTER_ONLY("CHARACTER_ONLY"),
    OFF("OFF");

    companion object {
        val DEFAULT: TimeSenseMode = GLOBAL
        fun parse(raw: String?): TimeSenseMode =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * 3.7.44：内置 time-sense（时间感）能力。
 *
 * 模型没有内部时钟：不知道现在几点、算不清「过了多久」，还容易把旧时间戳当成现在、
 * 说「刚刚 / 不久前 / 马上就好」，或者在下载/任务其实没完成时误报完成。
 * 开启后每次请求都把精确到秒的当前时间和这几条规则注入系统提示；可选择只对角色卡对话开启或全局开启。
 */
object TimeSense {
    fun enabled(mode: String?, hasCharacter: Boolean): Boolean = when (TimeSenseMode.parse(mode)) {
        TimeSenseMode.GLOBAL -> true
        TimeSenseMode.CHARACTER_ONLY -> hasCharacter
        TimeSenseMode.OFF -> false
    }

    fun line(now: Long = System.currentTimeMillis()): String {
        val tz = TimeZone.getDefault()
        val cal = Calendar.getInstance(tz, Locale.CHINA).apply { timeInMillis = now }
        val week = arrayOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val full = SimpleDateFormat("yyyy年M月d日 HH:mm:ss", Locale.CHINA).apply { timeZone = tz }.format(cal.time)
        val zone = tz.getDisplayName(false, TimeZone.SHORT, Locale.CHINA)
        return "【时间感 time-sense｜当前精确时间】$full $week（$zone）\n" +
            "规则：1) 你没有内部时钟，不要凭感觉说「现在 / 刚刚 / 不久前 / recently / a while ago」，凡是提到时间都用上面的时间或实际计算结果；" +
            "2) 对话或网页里的时间戳可能已经过期，先和当前时间比较再判断是不是「最新」；" +
            "3) 时长必须用两个时间相减得出，不要估；" +
            "4) 判断下载 / 任务 / 文件是否完成，必须检查真实状态（文件是否存在、大小、进度、日志或工具返回的结果），没有看到成功证据就如实说未完成，绝不能猜「已经下完了」；" +
            "5) 预估传输时间只能用 大小 ÷ 带宽 计算，不知道带宽就不要编具体秒数。"
    }
}
