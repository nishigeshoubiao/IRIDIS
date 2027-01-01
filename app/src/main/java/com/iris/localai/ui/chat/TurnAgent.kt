package com.iris.localai.ui.chat

import com.iris.localai.agent.core.AgentStep
import com.iris.localai.data.ChatMessage
import com.iris.localai.data.Role
import com.iris.localai.agent.core.StepStatus

/**
 * 3.0.0 Beta3 r5：手机指令（手电筒 / 亮度 / 音量 / 静音）只在这一轮带 phone 工具走智能体，
 * 不再像 r4 那样把智能体模式永久打开（之后每句普通对话都带上全部工具说明，预填充变长）。纯逻辑，单测 V300B3R5Test。
 */
object TurnAgent {
    const val PHONE = "phone"
    const val IMAGE = "generate_image"
    const val VIDEO = "generate_video"

    /** 对话模式下这一轮临时用的工具；null = 不临时开（智能体模式已开、不是手机指令、phone 工具被关、带了附件或引用）。 */
    fun oneShotTools(agentOn: Boolean, phoneCommand: Boolean, phoneEnabled: Boolean, hasAttachOrRefs: Boolean): Set<String>? =
        oneShotTools(agentOn, phoneCommand, phoneEnabled, imageCommand = false, imageEnabled = false, hasAttachOrRefs = hasAttachOrRefs)

    /** 3.7.90：手机指令和「画一张… / 生成图片…」在对话模式下各自临时只带对应的工具走一轮智能体。 */
    fun oneShotTools(
        agentOn: Boolean, phoneCommand: Boolean, phoneEnabled: Boolean,
        imageCommand: Boolean, imageEnabled: Boolean, hasAttachOrRefs: Boolean,
        videoCommand: Boolean = false, videoEnabled: Boolean = false,
    ): Set<String>? {
        if (agentOn || hasAttachOrRefs) return null
        val set = buildSet {
            if (phoneCommand && phoneEnabled) add(PHONE)
            if (imageCommand && imageEnabled) add(IMAGE)
            if (videoCommand && videoEnabled) add(VIDEO)
        }
        return set.takeIf { it.isNotEmpty() }
    }

    /** 这一轮走智能体：智能体模式开着、操作手机的屏幕任务、或临时工具。 */
    fun viaAgent(agentOn: Boolean, oneShot: Set<String>?): Boolean = agentOn || !oneShot.isNullOrEmpty()

    /** 这一轮交给模型的工具：智能体模式 = 全部已启用的；临时 = 只有那几个。 */
    fun <T> tools(all: List<T>, name: (T) -> String, agentOn: Boolean, oneShot: Set<String>?): List<T> =
        if (agentOn || oneShot.isNullOrEmpty()) all else all.filter { name(it) in oneShot }

    // ------------------------------------------------------------------ 3.7.237：接着上一轮媒体结果续改
    // 3.7.218 的工具精简只看当前这一句：上一轮刚生成视频，用户接着说「画质高点，动漫风格的」
    // 不含「视频/生成/拍/动画」，会被当成普通聊天只留 web，generate_video 被裁掉，模型只能回答
    // 「工具不可用」。这里根据紧邻的上一轮成功生成记录，把短句续改/重做意图保留对应的媒体工具。

    private val VIDEO_PATH_RE = Regex("""(?i)\bvideos/VID_[^\s`）)]+\.mp4\b""")
    private val IMAGE_PATH_RE = Regex("""(?i)\bimages/IMG_[^\s`）)]+\.(png|jpe?g|webp)\b""")

    /** 本轮用户明确要求、带风格/画质/主体等修改或重出含义的短句（动漫风格、换黑猫、再长一点…）。 */
    private val MEDIA_REFINE_CUE = Regex(
        """(?i)(画质|质量|清晰|高清|超清|画风|风格|动漫|二次元|写实|卡通|赛博|治愈|精细|细节|质感|光影|色调|颜色|配色|氛围|构图|分辨率|帧率|时长|更长|更短|长一点|短一点|慢一点|快一点|\d+(?:\.\d+)?\s*秒|声音|配音|音效|配乐|字幕|比例|横版|竖版|横屏|竖屏|镜头|运镜|动作|表情|姿势|背景|前景|主体|换成|改成|改为|换个|换一|变成|不要|去掉|加上|加个|加点|再来|再生成|再出|重新|重做|重画|重绘|再跑|再拍|出一版|再来一张|继续改|继续优化|优化|调整|改一下|改下|修一下|微调|稍微|一点|高点|大点|小点|多点|少点|亮一点|暗一点|更亮|更暗|更可爱|更帅|好看点|更好看)"""
    )

    private val MEDIA_REFINE_EXCLUDE = Regex(
        """(?i)(https?://|www\.|\.html?\b|<!doctype|\bhtml\b|\bcss\b|javascript|\bpython\b|代码|脚本|网页|网站|文件|文件夹|工作区|目录|apk|安装包|重命名|整理文件|搜索文件|读取文件|写入文件)"""
    )

    private fun isMediaStep(st: AgentStep): Boolean =
        st.status == StepStatus.OK && (st.tool == VIDEO || st.tool == IMAGE || st.videos.isNotEmpty() || st.images.isNotEmpty())

    /** 一条助手回复里成功生成的媒体工具集合（generate_video / generate_image）。 */
    fun generatedMediaTools(msg: ChatMessage): Set<String> {
        val out = LinkedHashSet<String>()
        for (st in msg.agentSteps) {
            if (!isMediaStep(st)) continue
            if (st.tool == VIDEO || st.videos.isNotEmpty()) out += VIDEO
            if (st.tool == IMAGE || st.images.isNotEmpty()) out += IMAGE
        }
        if (out.isEmpty()) {
            // 老对话/被压缩后的回复可能没有 step，只保留路径/成品文案兜底。
            if (VIDEO_PATH_RE.containsMatchIn(msg.content)) out += VIDEO
            if (IMAGE_PATH_RE.containsMatchIn(msg.content)) out += IMAGE
        }
        return out
    }

    /**
     * 当前用户消息之前紧邻的那条助手回复里生成的媒体工具。
     * 只看紧邻上一轮：如果中间已经聊过其它内容（那条助手回复没有生成媒体），就不再把更早的媒体当成“刚生成”。
     * [currentUserId] 为当前用户消息 id（消息列表已包含它）；null 表示列表末尾还没有当前消息。
     */
    fun previousMediaTools(messages: List<ChatMessage>, currentUserId: String? = null): Set<String> {
        if (messages.isEmpty()) return emptySet()
        val end = if (currentUserId != null) {
            val idx = messages.indexOfLast { it.id == currentUserId }
            if (idx > 0) idx else messages.size
        } else messages.size
        val prior = messages.subList(0, end)
        val lastReply = prior.lastOrNull { it.role == Role.ASSISTANT } ?: return emptySet()
        return generatedMediaTools(lastReply)
    }

    /**
     * 这句话是否在接着上一轮生成的图片/视频提修改或重出要求；是则返回应保留的媒体工具集合。
     * 明确的新任务（网页/代码/文件/网址）不保留；空话或过长内容不保留。
     */
    fun followUpMediaTools(text: String, previous: Set<String>): Set<String> {
        if (previous.isEmpty()) return emptySet()
        val t = text.trim()
        if (t.isEmpty() || t.length > 300) return emptySet()
        if (MEDIA_REFINE_EXCLUDE.containsMatchIn(t)) return emptySet()
        if (!MEDIA_REFINE_CUE.containsMatchIn(t)) return emptySet()
        return previous
    }

    /** 升级到 r5 时一次性关掉 r4 自动打开的智能体模式（返回要写入的新值；null = 不动）。 */
    fun migrateAgentMode(agentOn: Boolean, migrated: Boolean): Boolean? = if (!migrated && agentOn) false else null

    // ------------------------------------------------------------------ 3.7.218：按本轮意图精简工具
    // 之前智能体模式每轮都带全部 16+ 个工具和全部工具规则（约 9.5k token），普通聊天/问一句动漫
    // 也要先预填充近 1 万 token，既慢又把 32k 上下文一下顶到 11k。系统提示完全按本轮 tools 生成，
    // 所以只保留这轮真正可能用到的工具，提示词和预填充量一起缩小；用户 @ 的工具/技能仍然强制保留。

    private val URL_RE = Regex("(?i)https?://|www\\.[a-z0-9-]+\\.")
    private val FILE_EXT = Regex("(?i)[\\w\\-]+\\.(html?|xhtml|css|js|mjs|ts|tsx|jsx|json|md|txt|py|kt|java|svg|csv|xml|ya?ml|apk|zip|pdf|docx|xlsx)\\b")
    private val WEB_DEV = Regex("(?i)(\\.html?\\b|<!doctype|<html|html5?|css|javascript|three\\.?js|webgl|svg|前端|黑屏|脚本错误|not defined|is not a function|小游戏|微缩|三维|可视化|\\bh5\\b|web端|canvas|2d\\s*动画|二维动画|矢量动画|矢量图|vite|代码|脚本|工程|源码)")
    private val WEB_DEV_VERB = Regex("(?i)(网页|网站|页面|3d|动画|项目|微缩|场景).{0,20}(写|做|制作|生成|改|修|修复|改版|优化|完成|补全|继续|检查|验证|运行|预览|实现|开发|设计|搭建|创建)|(写|做|制作|生成|改|修|修复|优化|补全|检查|验证|运行|预览|实现|开发|设计|搭建|创建).{0,20}(网页|网站|页面|3d|动画|项目|微缩|场景)|(修复|重写|重构).{0,12}(网页|页面|网站|html|代码|脚本)")
    private val FILE_OPS = Regex("(?i)(文件|文件夹|工作区|目录|保存|导出|下载|读写|读取|写入|新建|创建|删除|删掉|移除|移动|重命名|改名|整理文件|清理文件|readme|markdown|apk|安装包|本地文件|进度|分批次)")
    private val CONTINUE_SHORT = Regex("^\\s*(继续|接着|继续做|继续修|继续改|接着做|接着修|接着改|继续吧|重试|开始|接着来)[吧。.!！]?\\s*$")
    private val BROWSER_ACTION = Regex("(?i)(浏览器|网址|链接|b站|bilibili|github|gitlab|release|(打开|访问).{0,12}(网页|网站|链接|网址|页面|url|http|www)|官网|up主|(搜索|搜|找|看).{0,8}(视频|文章|帖子|up主)|评论|点赞|投稿|登录|在线看|网页版)")
    private val TIDY_TASK = Regex("(?i)(删除|删掉|移除|移动|重命名|改名|整理文件|清理文件)")
    private val MEMORY_TASK = Regex("(?i)(记住|记一下|记下|别忘|偏好|以后都|以后请|称呼我|叫我)")
    private val CALC_TASK = Regex("(?i)(计算|算一下|算算|等于|多少|百分之|平方|根号|开方|公式|\\d+\\s*[+\\-*/×÷^%])")
    private val SKILL_TASK = Regex("(?i)(技能|skill|分批次|工作流)")
    private val MCP_TASK = Regex("(?i)(mcp|firecrawl|插件|外部工具|抓取|爬取|调用.{0,6}工具)")
    private val WEB_READ = Regex("(?i)(搜索|搜一下|搜搜|查一下|查一查|查资料|上网搜|网上搜|百度|谷歌|必应|新闻|天气|价格|最新|是什么|什么意思|是谁|哪个|哪部|哪款|怎么样|推荐)")
    private val STRONG_WEB_DEV = Regex("(?i)(\\.html?\\b|html5?|css|javascript|three\\.?js|webgl|svg|修复|报错|黑屏|打不开|脚本错误|写一个|写个|做一个|做个|制作|重写|重构|补全|改一下|改下|修改|代码|文件|项目|工作区|小游戏|微缩|三维|可视化|canvas|vite)")

    /**
     * 3.7.218：本轮智能体实际需要的工具名。纯函数，便于单测。
     * 普通对话只留 web（可联网查一下）；带图只留 image_search/read_image/web；只有明确文件/网页/代码、
     * 浏览器操作、生图/生视频、计算、记忆、技能、MCP 意图才加入对应工具。MCP 工具默认不铺进提示，
     * 除非用户 @ 了它或明确提到 MCP/抓取/插件。
     */
    fun relevantNames(
        all: List<String>,
        userText: String,
        hasImage: Boolean,
        hasFileAttachment: Boolean,
        hasAttachment: Boolean,
        explicitSkill: Boolean,
        forced: Set<String> = emptySet(),
        vision: Boolean = true,
        imageRequest: Boolean = false,
        videoRequest: Boolean = false,
    ): Set<String> {
        if (all.isEmpty()) return emptySet()
        val t = userText.trim()
        val searchingWeb = WEB_READ.containsMatchIn(t) && !STRONG_WEB_DEV.containsMatchIn(t)
        val webDev = WEB_DEV.containsMatchIn(t) || (WEB_DEV_VERB.containsMatchIn(t) && !searchingWeb)
        val fileTask = FILE_EXT.containsMatchIn(t) || FILE_OPS.containsMatchIn(t) || CONTINUE_SHORT.containsMatchIn(t) ||
            hasFileAttachment || webDev
        val browserTask = webDev || URL_RE.containsMatchIn(t) || BROWSER_ACTION.containsMatchIn(t) ||
            CONTINUE_SHORT.containsMatchIn(t)
        val out = LinkedHashSet<String>()
        out += "web"
        if (fileTask) out += listOf("list", "read", "write", "edit")
        if (fileTask && TIDY_TASK.containsMatchIn(t)) out += "tidy"
        if (fileTask) out += "plan"
        if (browserTask) out += "browser"
        if (hasImage) {
            out += "image_search"
            if (!vision) out += "read_image"
        }
        if (hasAttachment) out += "attachment"
        if (imageRequest) out += IMAGE
        if (videoRequest) out += VIDEO
        if (MEMORY_TASK.containsMatchIn(t)) out += "memory"
        if (CALC_TASK.containsMatchIn(t)) out += "calculator"
        if (explicitSkill || SKILL_TASK.containsMatchIn(t)) out += "skill"
        if (MCP_TASK.containsMatchIn(t)) all.filterTo(out) { it.startsWith("mcp_") }
        out += forced
        // 只保留本轮确实启用/存在的工具，避免把不存在的名字塞回列表。
        return out.filterTo(LinkedHashSet()) { it in all }
    }
}
