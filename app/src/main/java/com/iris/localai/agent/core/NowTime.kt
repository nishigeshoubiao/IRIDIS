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
    private val EXPLICIT_IMAGE = Regex("(?i)(生成图片|生成一张图|生成照片|画一张|画个|画一幅|画一只|画一个|画图|生个?图|生一张图|改图|修图|换背景|以[^，。,.!?！？\\n]{0,24}(素材|图片|参考图|图)[^，。,.!?！？\\n]{0,20}(为|作为|当做)?[^，。,.!?！？\\n]{0,8}(底图|参考图|原图)|(编辑|修改|重绘|风格化|换画风|改画风)[^，。,.!?！？\\n]{0,10}(图片|照片|插画|立绘|图|海报)|生成[^，。,.!?！？\\n]{0,36}(图片|照片|插画|头像|壁纸|海报|写真|立绘|表情包)|帮我画|给我画|draw\\s+(?:me\\s+)?(?:a|an|some)|generate\\s+(?:an?\\s+)?(?:image|picture|photo|illustration|poster|avatar|wallpaper)|create\\s+(?:an?\\s+)?(?:image|picture|illustration|poster|avatar|wallpaper)|paint\\s+(?:a|an|me)|make\\s+(?:me\\s+)?(?:an?\\s+)?(?:image|picture|drawing|illustration))")
    /** 3.7.220：带了参考图时的「再生成 / 重新生成 / 照着这张图重画」等省略式说法（"图片"常在"生成"前面， EXPLICIT_IMAGE 匹配不到）。 */
    private val REFERENCE_IMAGE = Regex("(?i)(再|重新|从新)\\s*(生成|画|出图|生图|绘制)|重画|重绘|(重做|再做)(一)?(张|幅|个)?图|(照着?|按着?|按照|参照|参考|根据|对着|看着|看看|看下|看一下|结合|用|拿).{0,24}(图|图片|照片|这个|这张|参考|它).{0,24}(生成|画|重画|重绘|改|修|做|出图|生图|绘制)|(这张|这个|参考|原|上传的?|发的?)(图|图片|照片).{0,12}(再|重新|重画|重绘|改|修|换|调整)")
    private val VIDEO_WORD = Regex("(?i)(视频|短片|动画|运镜|镜头|vlog|sora|runway|可灵|kling|pika|ltx|[0-9]+\\s*(s|秒))")
    private val IMAGE_PROMPT_WORD = Regex("(?i)(图片|照片|插画|头像|壁纸|海报).{0,3}(提示词|提示语|prompt)")
    private val ASK_IMAGE_PROMPT = Regex("(?i)(写|生成|给|来|改|优化|润色|翻译|整理|列|提供).{0,10}(提示词|提示语|prompt)")
    private val NOT_IMAGE = Regex("(?i)(不要|别|不用|停止|取消|不想).{0,8}(画|生图|生成图|生成图片|生成照片)|(怎么|如何|为什么|为啥|怎样|教程|步骤|方法|能不能|可不可以|可以吗).{0,12}(画|生图|生成图|生成图片|生成照片|生成一张|出图)")
    /** 3.7.123：用户明确要求真正产出一段视频（"生成一段 3 秒的…跳舞视频"），不是写提示词/关键词或问怎么生成。 */
    private val EXPLICIT_VIDEO = Regex("(?i)(生成|做|制作|拍|创作|来一段|来一个|出)[^，。,.!?！？\\n]{0,24}(视频|短片|动画)|(视频|短片)生成|文生视频|图生视频|generate\\s+(?:a\\s+|an\\s+|me\\s+)?(?:[0-9]+\\s*(?:s|sec|seconds?)\\s*)?video|make\\s+(?:me\\s+)?(?:a\\s+|an\\s+)?(?:[0-9]+\\s*(?:s|sec|seconds?)\\s*)?video")
    private val NOT_VIDEO = Regex("(?i)(不要|别|不用|停止|取消|不想).{0,8}(视频|生成视频|做视频)|(怎么|如何|为什么|为啥|怎样|教程|步骤|方法|能不能|可不可以|可以吗).{0,12}(生成|做|制作|拍)视频")
    private val ASK_VIDEO_PROMPT = Regex("(?i)(视频|短片).{0,4}(提示词|提示语|prompt|关键词)|(写|生成|给|来|改|优化|润色|翻译|整理|列|提供).{0,12}(视频提示词|视频关键词|分镜脚本|视频脚本)")

    /** 用户只是让写/改写/优化/翻译提示词（或视频提示词），不要求立即生图。 */
    fun isPromptWriting(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 240) return false
        if (!PROMPT_WORD.containsMatchIn(t)) return false
        if (!ASK_PROMPT.containsMatchIn(t)) return false
        if (IMAGE_PROMPT_WORD.containsMatchIn(t)) return true
        if (EXPLICIT_IMAGE.containsMatchIn(t)) return false
        return true
    }

    fun isVideoRelated(text: String): Boolean = VIDEO_WORD.containsMatchIn(text)

    /** 3.7.90：对话模式里直接说「画一张… / 生成图片…」时，这一轮临时带上 generate_image 走一次智能体。 */
    fun isImageRequest(text: String, hasImage: Boolean = false): Boolean {
        val t = text.trim()
        // 3.7.139: 详细构图/风格描述很容易超过 500 字（电影海报提示词常见 600~1500 字），
        // 以前直接判否会让长海报请求落入持续模式拆批，生图被拆成多轮重复执行、聊天来回跳。
        if (t.isEmpty() || t.length > 8000) return false
        if (NOT_IMAGE.containsMatchIn(t)) return false
        if (ASK_IMAGE_PROMPT.containsMatchIn(t)) return false
        if (isPromptWriting(t)) return false
        // 3.7.220：带参考图时补认「这不像，看看图片再生成 / 重新生成 / 照着这张重画」；
        // 否则这一轮会被当成普通识图，3.7.218 的工具裁剪会把 generate_image 删掉。
        return EXPLICIT_IMAGE.containsMatchIn(t) || (hasImage && REFERENCE_IMAGE.containsMatchIn(t))
    }

    /** 3.7.123：和 isImageRequest 对齐——用户直接要求生成视频时，这一轮交给 generate_video 真正生成 MP4。 */
    fun isVideoRequest(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 8000) return false
        if (NOT_VIDEO.containsMatchIn(t)) return false
        if (ASK_VIDEO_PROMPT.containsMatchIn(t)) return false
        if (isPromptWriting(t)) return false
        return EXPLICIT_VIDEO.containsMatchIn(t)
    }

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

    private val PUNCT = Regex("[^\\p{L}]+")
    private val ACK = Regex("^(?:好的|好|嗯|哦|ok|okay)+$")
    private val CJK_GREETING = Regex("^(?:你好|您好|你好呀|你好啊|嗨|哈喽|在吗|在不在|在嘛|早上好|早安|上午好|中午好|下午好|晚上好|晚安|谢谢|多谢|感谢你|谢谢你)+$")
    private val EN_GREETING = Regex("^(?:hello|hi|hey|hiya|goodmorning|goodafternoon|goodevening|thanks|thankyou|thanksalot)+$")

    /**
     * 3.7.153：纯问候/寒暄直接本地秒回，不加载智能体系统提示、工具定义和工作区，
     * 也不调用模型。之前「你好」也要带上约 9.5k token 的智能体提示走一次模型，
     * 既慢（10~40 秒）上下文又一下涨到 10k；这里只处理整句就是寒暄的情况，
     * 「你好，帮我做…」这类带任务的句子不会命中。
     */
    fun greetingReply(text: String): String? {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > 32) return null
        val t = PUNCT.replace(raw, "").lowercase()
        if (t.isEmpty()) return null
        if (ACK.containsMatchIn(t)) return "好的，有需要随时告诉我。"
        val zh = CJK_GREETING.containsMatchIn(t)
        if (zh) {
            return when {
                t.contains("谢谢") || t.contains("多谢") || t.contains("感谢") -> "不客气，还有什么需要帮忙的吗？"
                t.contains("在吗") || t.contains("在不在") || t.contains("在嘛") -> "在的，有什么可以帮你的吗？"
                t.contains("晚安") -> "晚安，好好休息。"
                t.contains("早安") || t.contains("早上好") || t.contains("上午好") -> "早安！今天有什么需要帮忙的吗？"
                t.contains("晚上好") -> "晚上好！有什么我可以帮你的吗？"
                else -> "你好！有什么我可以帮你的吗？"
            }
        }
        if (EN_GREETING.containsMatchIn(t)) {
            return when {
                t.contains("thank") -> "You're welcome! Anything else I can help with?"
                t.startsWith("goodmorning") -> "Good morning! How can I help you today?"
                t.startsWith("goodafternoon") -> "Good afternoon! How can I help you today?"
                t.startsWith("goodevening") -> "Good evening! How can I help you today?"
                else -> "Hello! How can I help you today?"
            }
        }
        return null
    }
}
/**
 * 3.7.104: `/goal` 长期任务模式。
 * 用户的 `/goal ...` 或明确写了 goal 任务规则（不得随意结束 / 执行多轮 / 结束 goal 视为最终交付）时，
 * AgentLoop 不再把一次「没有工具调用」的正文当成最终交付，而是自动推它继续做到全部完成并验证。
 */
object GoalIntent {
    private val CMD = Regex("(?im)^\\s*/goal(?:\\s|$)")
    private val CONTINUOUS = Regex("(?im)^\\s*/(持续|持续模式|continuous)(?:\\s|$)")
    private val RULES = Regex("(?i)(不得随意结束\\s*goal|结束\\s*goal\\s*视为最终交付|可以执行多轮.{0,40}(?:goal|任务))")
    private val DONE = Regex("\\[GOAL_DONE]")

    fun isGoal(text: String): Boolean = CMD.containsMatchIn(text) || RULES.containsMatchIn(text)
    /** 3.7.133：消息里输入 /持续 或 /持续模式，开启单轮持续模式。 */
    fun isContinuousCommand(text: String): Boolean = CONTINUOUS.containsMatchIn(text)

    fun hasDone(text: String): Boolean = DONE.containsMatchIn(text)

    fun stripDone(text: String): String = text.replace(DONE, "").trimEnd()
}
