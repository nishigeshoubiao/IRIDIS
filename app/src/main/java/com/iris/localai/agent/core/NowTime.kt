package com.iris.localai.agent.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** 给每次模型请求注入「现在」：模型训练数据有截止日期，不告诉它就会一直以为还是旧年份。 */
object NowTime {
    fun line(now: Long = System.currentTimeMillis()): String {
        val tz = TimeZone.getDefault()
        val cal = Calendar.getInstance(tz, Locale.CHINA).apply { timeInMillis = now }
        val week = arrayOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val fmt = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).apply { timeZone = tz }
        val zone = tz.getDisplayName(false, TimeZone.SHORT, Locale.CHINA)
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        return "【当前时间】${fmt.format(cal.time)} $week（$zone）。涉及「今天/现在/最新/日期/星期/几点了」一律以此为准，不要凭记忆猜日期；搜索「最新」信息时把「${year}年${month}月」写进搜索词，并核对结果发布日期。"
    }
}


/** 告诉模型自己当前加载的是什么模型：被问「你是哪个模型」时直接报型号，不要含糊自称代理。 */
object ModelIdentity {
    fun line(modelName: String?): String {
        val n = modelName?.trim().orEmpty()
        val me = if (n.isEmpty()) "当前手机上加载的本地模型" else "本地模型「$n」"
        return "【身份】你当前运行的是${me}。用户问「你是哪个模型/什么版本/你是谁」时：直接回答你运行的模型名称${if (n.isEmpty()) "" else "「$n」"}，可补充「在 IRIS 本地运行」；" +
            "不要自称「IRIS 的代理」「IRIS」或「Google DeepMind 开发的一系列模型架构中的一部分」，不要猜成 GPT / Gemini / DeepSeek 等其他模型，也不要编造型号。只有用户问助手叫什么名字时，才说应用叫 IRIS。身份/简单对比类问题直接一两句话回答，不要长篇思考或调用工具。"
    }
}

/**
 * 3.7.18：识别「只是让写/改提示词」的请求（尤其视频提示词）。
 * 这类请求直接输出提示词即可，不能因为本机有 generate_image 就反复纠结要不要画图。
 */
object PromptIntent {
    private val PROMPT_WORD = Regex("(?i)(提示词|提示语|prompt)")
    private val ASK_PROMPT = Regex("(?i)(写|生成|出|给|来|做|改|优化|润色|翻译|整理|列|提供|想|要|帮).{0,14}(提示词|提示语|prompt)|(提示词|提示语|prompt).{0,6}(吧|吗|呢|一下|$)")
    /** 明确要求真正产出一张图片（"用这个提示词生成一张图" 仍要允许生图工具）。 */
    private val EXPLICIT_IMAGE = Regex("(?i)(生成图片|生成一张图|生成照片|画一张|画个|画一幅|画图|生图(?!提示词)|改图|修图|换背景|生成.{0,6}(图片|照片|插画|头像|壁纸|海报)|帮我画|给我画)")
    private val VIDEO_WORD = Regex("(?i)(视频|短片|动画|运镜|镜头|vlog|sora|runway|可灵|kling|pika|ltx|[0-9]+\\s*(s|秒))")

    /** 用户只是让写/改写/优化/翻译提示词（或视频提示词），不要求立即生图。 */
    fun isPromptWriting(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 240) return false
        if (!PROMPT_WORD.containsMatchIn(t)) return false
        if (!ASK_PROMPT.containsMatchIn(t)) return false
        if (EXPLICIT_IMAGE.containsMatchIn(t)) return false
        return true
    }

    fun isVideoRelated(text: String): Boolean = VIDEO_WORD.containsMatchIn(text)

    /**
     * 3.7.59：用户在问「你能干嘛 / 你会什么 / 你有什么功能」——直接用文字介绍能力，绝不调用工具
     * （小模型容易在能力问题里乱调 image_search，然后回一句「请上传图片」）。
     */
    private val CAPABILITY_Q = Regex("^(你|您)(现在|到底|都)?(能|会|可以)?(帮我)?(干|做|帮|聊)?(嘛|啥|什么|哪些|什么功能|什么能力|啥功能|干什么|做什么|帮什么|帮啥|干嘛|干啥|做什么用|有什么用|干嘛用)(的)?$|^(你|您)(现在|到底|都)?(有|还有)(什么|哪些|啥)(功能|能力|本事|用处|用)|^介绍一下(你|您)?(自己|你自己|的能力|的功能)|^(你|您)是谁$|^你是什么(模型|ai|助手)$")
    fun isCapabilityQuestion(text: String): Boolean {
        var t = text.trim().lowercase()
        if (t.isEmpty() || t.length > 30) return false
        t = t.replace(Regex("[\\s，,。.!！?？~～、]"), "")
        for (g in listOf("你好", "您好", "嗨", "哈喽", "hello", "hi")) if (t.startsWith(g)) { t = t.removePrefix(g); break }
        if (t.isEmpty()) return false
        return CAPABILITY_Q.containsMatchIn(t)
    }
}

/** 3.7.13: 身份/简单对比/写提示词等不需要长推理的问题，直接回答（关闭思考，避免几秒~几十秒的空想）。 */
object FastReply {
    private val IDENTITY = Regex("(?i)(你是谁|你叫什么|你是什么模型|你是哪个模型|你是哪款模型|你是什么版本|什么模型|哪个模型|哪款模型|什么版本|who are you|what model|which model|your model)")
    private val SIMPLE_CMP = Regex("(?i)(和|跟|与)?\\s*.{0,12}(gpt|chatgpt|claude|gemini|deepseek|大模型)\\s*.{0,12}(比|差|区别|差距)")

    fun noThink(text: String, hasAttachments: Boolean = false): Boolean {
        val t = text.trim()
        if (hasAttachments || t.isEmpty()) return false
        // 写提示词（如「帮我生成视频提示词」）直接回答，不进入长思考，也不让模型纠结是否调用生图
        if (PromptIntent.isPromptWriting(t)) return true
        // 3.7.38：GenUI 卡片只需要照规则输出 schemaJson，不需要长思考（省 10 秒以上）
        if (GenuiNative.wants(t)) return true
        if (t.length > 80) return false
        return IDENTITY.containsMatchIn(t) || SIMPLE_CMP.containsMatchIn(t)
    }
}