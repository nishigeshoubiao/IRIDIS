package com.iris.localai.agent.core

import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.context.ToolRollup
import com.iris.localai.agent.tools.*
import com.iris.localai.agent.mcp.McpSchema
import com.iris.localai.agent.mcp.McpTool
import com.iris.localai.agent.web.*
import com.iris.localai.agent.workspace.*
import com.iris.localai.engine.PromptMessage
import com.iris.localai.util.DeliverableIntent
import com.iris.localai.util.TokenEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class StepStatus { RUNNING, ASKING, OK, ERROR, DENIED }

/** One tool step of an agent reply; stored on the assistant message and drawn as a card. */
@Serializable
data class AgentStep(
    val id: String = UUID.randomUUID().toString(),
    /** Tool name (or "格式错误" for a call that could not be read). */
    val tool: String,
    val args: String = "",
    val result: String = "",
    val status: StepStatus = StepStatus.RUNNING,
    /** Tool output as the model saw it (capped), for the expanded card. */
    val detail: String = "",
    /** what the model thought/wrote in the turn that made this call (shown above the card). */
    val lead: String = "",
    /** the card header for people (搜索「q」, 读取 a.txt); [args] stays the model-facing form. */
    val title: String = "",
    /** the plan after a `plan` step, drawn as a checklist (never from [detail]). */
    val plan: Plan? = null,
    /** workspace-relative pictures the step made (generate_image), drawn as thumbnails. */
    val images: List<String> = emptyList(),
    /** 3.7.123: workspace-relative videos the step made (generate_video), played in the step card. */
    val videos: List<String> = emptyList(),
)

/**
 * The system prompt for 智能体 mode: compact (2.3: ≤ 600 estimated tokens with every tool on),
 * and only the enabled tools are listed. English for token economy; the model answers in Chinese.
 */
/** 3.7.52: 真正的硬失败文案（401/403/429 等数字用下面的正则单独认，避免页面数字「4294」误判）。 */
private val HARD_FAIL_WORDS = listOf("rate limit", "quota", "invalid arguments", "invalid tool", "path must start with", "unauthorized", "forbidden", "too many requests")
private val HARD_HTTP_CODE = Regex("(?im)(?:http(?:\\s*(?:status|error|code))?\\s*[:=]?\\s*|status(?:\\s*code)?\\s*[:=]?\\s*|error:\\s*)(401|403|429)\\b|\\b(401|403|429)\\s+(?:too many requests|forbidden|unauthorized)\\b")

object AgentPrompt {
    /**
     * how the model is told to call tools. Qwen-family models (Qwen2.5/3, Agents-A1,
     * DeepSeek-R1-Distill-Qwen, Hermes) are trained on `<tool_call>{"name":…,"arguments":…}</tool_call>`;
     * everything else gets the neutral fenced block. The parser accepts both either way.
     */
    enum class CallStyle { QWEN, FENCE }

    fun styleFor(modelName: String?): CallStyle {
        val n = modelName.orEmpty().lowercase()
        return if (QWEN_HINTS.any { n.contains(it) }) CallStyle.QWEN else CallStyle.FENCE
    }

    private val QWEN_HINTS = listOf("qwen", "agents-a1", "agents_a1", "hermes", "qwq", "minicpm4", "internlm3")

    /**
     * system prompt laid out after Claude Code's: who you are → rules → how to call tools
     * (one concrete example) → tools → environment. Short imperative lines, one rule each.
     *
     * 预填充提速: ordered for KV-cache prefix reuse — everything that never changes within a
     * conversation comes first and is byte-identical between turns (persona, rules, call format,
     * the enabled tools in a fixed order), then the semi-stable parts (skills, plan-mode switch,
     * the user's own instructions, the frozen long-term memory). Nothing volatile lives here: the
     * conversation's plan rides on the newest user turn ([planNote]) and compaction summaries lead
     * the history (ContextAssembly / ContextPlanner), so a plan update or a compaction no longer
     * invalidates the cached system prompt. Wording trimmed (2.3: ~780 → ~570 estimated tokens with
     * every tool on). Every token here is prefilled on the phone.
     */
    fun build(
        tools: List<AgentTool>, userSystem: String = "", style: CallStyle = CallStyle.FENCE,
        /** skills found in the workspace (listed only while the skill tool is on). */
        skills: List<SkillInfo> = emptyList(),
        /** 按需载入: [ActivateTool.LAZY] groups are listed by name only. */
        lazy: Boolean = false,
        /** 计划模式: plan first, wait for the user's OK, then do it. */
        planFirst: Boolean = false,
        /** the frozen long-term-memory block (last: semi-stable, after the user's instructions). */
        memory: String = "",
        /** 先问清楚: vague task / image request → ask 1–2 short questions first. */
        askFirst: Boolean = false,
        /** 3.7.1 第二包：今天（日期、星期、时区；不含钟点，一天内逐字不变，不影响 KV 缓存）。null = 不写。 */
        today: java.time.ZonedDateTime? = java.time.ZonedDateTime.now(),
    ): String = buildString {
        // fixed tool order whatever the caller passes (byte-identical prefix for the KV cache).
        val tools = tools.distinct().sortedBy { t -> TOOL_ORDER.indexOf(t.name).let { if (it < 0) Int.MAX_VALUE else it } }
        // 3.7.218：有联网工具时下面 webOn 段已经讲了「不懂就搜」，这里不再重复一遍（省一条长规则）。
        val webOn = tools.any { it.name == WebTool.name || it.name == "web_search" }
        append("You are a local AI assistant running in the IRIS app on the user's Android phone.\n")
        append("【思考语言】<think> 推理必须全程用简体中文，禁止英文长篇思考；代码、路径、工具名可保留原文。\n\n")

        append("# Rules\n")
        // 3.0：规则三行可在 设置 › 提示词 改写（默认逐字不变）
        append(com.iris.localai.prompts.Prompts.get(com.iris.localai.prompts.PromptKey.AGENT_RULES).trimEnd()).append('\n')
        // "then report their findings" was lost in the 2.1.6 trim ("When done, answer briefly
        // with what you did"): small models ended a news search with "已搜索" or nothing at all.
        if (askFirst) append(com.iris.localai.prompts.Prompts.get(com.iris.localai.prompts.PromptKey.AGENT_ASK_FIRST)).append('\n')
        // 3.7.58: 删掉「懂梗助手」技能——不懂就自己搜，禁止反问用户或先征求同意。
        // 3.7.218：有 web 工具时由下方 webOn 规则统一说明，这里只在没有联网工具时保留。
        if (!webOn) append("- 遇到不懂的东西（网络梗/黑话/新词/缩写/人名/主播/事件）：不要反问用户，也不要问「要不要联网搜」；没有联网工具就按已有知识给出最可能的解释（1~2 句），再回答或接话。先问清楚只用于缺少关键信息的创作、生成、修改、删除、登录/付款任务。\n")
        append('\n')

        append("# Tool calls\n")
        append("Call a tool with ONLY this, then stop and wait:\n")
        // 3.7.1：示例用真实工具名和真实参数（实测 2B 会照抄「工具名 / 参数」占位，照抄真实调用至少能跑）
        val ex = example(tools)
        append(callBlock(ex.first, ex.second, style)).append('\n')
        append("- One call per reply, valid JSON. Results come in <tool_response>; never write one.\n")
        append("- Only the names below; asked about tools, reply in words.\n")
        // 3.7.1 第二包（RJ 12-17 22:24：只说「你好」也去读工作区文件）：示例旁边放一条不调用的反例
        append("- No tool needed: just answer, e.g. 你好 → 你好！有什么可以帮你？\n")
        append("- 正文里写「我将调用/请稍等/正在搜索/正在定位/接下来我将…」不算调用：需要工具时必须直接输出上面的 tool 代码块并停止；不能只写一句「请稍等」就结束。\n")
        append("- 绝不编造工具结果或链接（如 example.com）；只有 <tool_response> 里的内容才是真实结果。\n")
        append("- 工具调用功能始终可用：绝不要输出「模型无法生成工具调用 / 原因：api」这类错误说明或道歉；需要工具时直接按上面的格式输出一个 tool 调用，然后停止。\n")
        append("- 工具失败时不要连续重试同一个工具（尤其 rate limit、配额限制、Invalid arguments、路径/参数错误）：立即换另一个可用工具，或直接按已有信息回答；例外：browser 找不到元素、点空了、没点中输入框只是页面没到位，不算真失败——先 browser(action=read) 看最新元素编号、换文字或按截图 x,y 坐标多试几次，不要就此放弃。MCP 限流/报错时优先改用内置 web / image_search。\n\n")

        if (tools.isNotEmpty()) {
            // grouped, one shared hint per group. Group order and tool order are fixed
            // (enum order, then [AgentTools.all] order), so the text is identical turn after turn.
            // the time format once in the header (phone + schedule; also for activate'd groups).
            append("# Tools (? = optional")
            if (tools.any { it.promptLine.contains("time?") }) append("; time = ").append(TIME_FORMAT).append(", local")
            append(")\n")
            val activatable = lazy && tools.any { it.name == ActivateTool.name }
            val folded = if (activatable) tools.filter { it.group in ActivateTool.LAZY } else emptyList()
            val shown = tools.filter { it !in folded && (it.name != ActivateTool.name || folded.isNotEmpty()) }
            // Groups with a shared hint get a header; 2.3: the rest are listed together under "Other",
            // one tool per line without bullets (fewer tokens, same information).
            val (hinted, plain) = shown.partition { it.group.hint.isNotEmpty() }
            hinted.groupBy { it.group }.toSortedMap(compareBy { it.ordinal }).forEach { (g, ts) ->
                append("## ").append(g.title).append(" — ").append(g.hint).append('\n')
                ts.forEach { append(it.promptLine).append('\n') }
            }
            if (plain.isNotEmpty()) {
                append("## ").append(ToolGroup.OTHER.title).append('\n')
                plain.sortedBy { it.group.ordinal }.forEach { append(it.promptLine).append('\n') }
            }
            if (webOn) {
                append("- 问「最新/今天/发布/价格/版本」：搜索词必须带当前年月（如 2026年12月）；先看每条结果的发布日期，若没提到最新版本或日期很旧，必须换更具体的关键词（具体版本号/官网 release notes + 当前年月）再搜，严禁拿旧页面当「最新」。\n")
            }
            if (webOn) {
                append("- 工具选择：用户说「搜/查/搜索一下/找一下/看看」某样东西，或问新闻、价格、版本、天气、人物、作品、地点、概念、常识等任何外部信息：一律用 web 联网搜网页或读那页，禁止用 list 查这些。list 只查用户自己的工作区文件和 config/，只有用户明确说「在我发给你的文件/之前聊过的记录里找」或找本地文件时才用；list 没找到就立刻改用 web，不要换关键词反复搜本地；list 搜到的旧记录也不能当作网上的最新信息。\n")
            }
            if (webOn) {
                append("- 不知道的梗/词/人/事（如「康神开播了」「路边」「五连跳」）：必须直接调用 web(query=\"原词 + 什么梗/什么意思/是谁\") 或 web_search 搜一下，再解释并回答/接话；不要反问用户，也不要问要不要搜；解释最多 1~2 句，然后必须直接回答用户真正的问题（问比较/评价/是不是，就给出明确结论）。搜不到就按字面和上下文给出最可能的解释并说明是推测，不要编造出处。\n")
            }
            if (tools.any { it.name == "browser" }) {
                append("- 用 browser 找视频/文章：先 read，优先点快照里标了 [视频] 的链接；标了 [活动/广告/推广，不是视频] 或 [直播，不是视频] 的卡片不要点；点错进了活动页/广告页就直接 browser(action=back) 返回换一个，不要反问用户。\n")
                append("- 用户已经给了网址/链接（http… 或 github.com/… 等）：第一步直接 browser(action=\"open\", url=\"完整网址\") 打开，禁止把网址当关键词丢进 web_search 或搜索引擎；如果已经在搜索结果页且第一条/明显匹配的就是目标链接，立刻 browser(action=\"click\", id=编号) 点进去，不能只看搜索摘要就回答。\n")
                append("- 用户说「浏览器打开 B站 / 打开某网站」：第一步直接 browser(action=\"open\", url=\"https://www.bilibili.com/\") 打开官网（b站/bilibili/哔哩哔哩 都会自动转成官网），然后再 read 看页面、搜索。web_search 之后浏览器常留在上一次的必应/谷歌搜索页（标题像「这是哪个明星 - 搜索」），那只是残留页：不要点里面的链接（新窗口/脚本拦截，点了不会跳转），不要在上面输入，直接 open 目标网站。若点击后工具报「点击后页面没跳转」，立刻用工具给出的地址 browser(action=\"open\", url=地址)，别再说已打开。\n")
                append("- 在 B站搜索 UP 主/视频：open B站首页后 read，找页面顶部搜索框（input:search，placeholder 搜索）用 type(id=搜索框编号, text=UP主名, submit=true) 搜，再看结果点对应 UP 主/视频。B站页面顶部的「投稿」是上传视频按钮（点了会进 member.bilibili.com 创作中心投稿页），绝对不要点「投稿」；「会员购」「下载客户端」「游戏中心」「直播」「创作中心」也不要乱点。若误进了 member.bilibili.com 投稿页，那不是登录页，不要让用户扫码；立刻 browser(action=\"back\") 或 open 回 B站首页重新搜索。\n")
                append("- 在网站里搜索（如 B站首页搜索框）：一步 browser(action=\"type\", id=搜索框编号, text=关键词, submit=true) 输入并提交（或 type 后 press(key=Enter)），工具会自动提交搜索并等结果页加载；必须看到页面标题/网址变成搜索结果页、出现结果卡片才算搜到，如果还在首页/只是输入框里打上了字，就继续提交，绝不能谎称「已经显示搜索结果」。\n")
                append("- 评论/发的文字必须严格按用户要求，不得擅自改写或替换：用户说「评论三个狗头」= 只发一条评论，内容为 [doge][doge][doge]（B站狗头表情代码 [doge]，三个狗头 = 三个 [doge] 连写；禁止改成「哈哈」「笑哭」，禁止拆成三条评论）；用户说评论什么别的文字就原样抄写。B站评论回车不提交：type(submit=true) 后文字还在时，不要只按回车——read 找标着「←发布按钮」的 button 编号用 click(id=编号) 点它（或 click(x=…, y=…) 点蓝色「发布」）；发完必须在快照/截图里看到内容一致的评论，才算完成。\n")
                append("- 下载 GitHub 仓库里编译好的 APK：打开仓库页后先 read，看快照顶部【重点链接】或页面右侧 About 下方的 Releases / 最新版本链接（如 IRIDIS 3.7.4 Latest），直接 browser(action=\"click\", id=编号) 点它进入 Releases；不要点不存在的 \"IRIDIS.apk\"，不要在 README 文字里猜下载按钮；Releases 页面里 Assets 下的蓝色文件名 XXXXX.apk 就是下载链接（快照里标 [APK下载链接，点它下载]），直接 browser(action=\"click\", id=编号) 或 click(text=文件名) 点它即可下载，也可以 browser(action=\"download\", url=完整链接)；不要点版本标题/Release 标题，不要问用户下载按钮在哪；快照没看到 .apk 就先 browser(action=read) 或 scroll 后 read 再找，只有下载工具确认成功才说已下载，没有发布 APK 就如实说明。\n")
            }
            if (tools.any { it.name == "image_search" } || webOn) {
                append("- 用户发来图片只让你识别/提取/翻译图片上的文字（如「识别图片上面的英文」「翻译图里的字」）：直接读图回答，不要调用 image_search、web_search、firecrawl 或抓网页；image_search 用于反查图片内容本身（出处/作品/角色/人物/画师/同款/地点等）。\n")
            }
            if (tools.any { it.name == "image_search" }) {
                append("- 用户发来图片并问出处、电影/电视剧/综艺/动漫/漫画、明星/演员/歌手/人物、画师/画手/插画师/作者，或问这是什么/同款/哪里拍的等任何识图来源问题：第一步直接调用 image_search()（无参数；App 会按问题自动选引擎：电影/明星/演员/真人优先 360/百度通用识图，动漫/插画/画师优先 SauceNAO/trace.moe/ascii2d/IQDB，返回后按实际结果回答）。第一步只输出 image_search() 调用，不要先写答案或猜测；在它返回前不要调用 firecrawl_scrape、firecrawl_search、web_search、skill 或浏览器。\n")
        append("- image_search 返回后若仍没有确定答案（置信度低、只有画面描述、候选不明确），必须再用内置 web 搜索 OCR 文字/水印/UP主名/画面主体或候选名 + 电影/动漫/演员/明星/画师 交叉核实：query 必须写候选名/关键词（如「白敬亭 边程 演员 对比」），不能把「这是哪个明星」这种原问题再搜一遍；若 MCP 搜索失败/限流仍优先用内置 web，不要重复调用同一个失败 MCP；电影/明星/演员类不要只凭画面猜，搜一次仍不确定就如实列出候选并说明无法确认。\n")
            }
            if (tools.any { it.name == "generate_image" }) {
                append("- 只有用户明确要求「生成/画/修改一张图片」时才调用 generate_image。用户只是让你写/改写/优化/翻译提示词（尤其视频提示词），或要求生成视频时：禁止调用 generate_image，也不要反复思考要不要画图，直接用文字输出提示词/回答。\n")
                append("- 调用 generate_image 时，prompt 要写成完整具体的画面描述：主体+动作+场景+构图+光线/色调+风格+画质，优先英文；用户说得简短时先补齐细节再调用，不要只把用户原话原样塞进 prompt。App 会在生图前自动短暂卸载聊天模型、生图完成后切回。\n")
                append("- 用户发来图片并要求修改/重绘/换背景/以图生图时，必须把本轮图片作为参考图传给 generate_image：image=\"@attachment_path:1\"（素材 N 就填对应编号）；即使漏传，App 也会自动使用本轮第一张图片附件，禁止只凭文字提示词从零生成。\n")
            }
            if (tools.any { it.name == "generate_video" }) {
                append("- 用户明确要求生成/做/拍一段视频（包括「生成一段 3 秒的…跳舞视频」这类带时长的请求）时：必须第一步直接调用 generate_video 真正生成 MP4，禁止回答「我无法生成视频」，也不要只给提示词/关键词或调用 generate_image。\n")
                append("- 调用 generate_video 时，prompt 要写成完整具体的视频描述：主体+动作+场景+镜头运动+光线/色调+风格；用户说得简短时先补齐细节，但必须保留用户指定的主体和时长，用户说 3 秒就传 duration=3（默认 3 秒）。App 会自动短暂卸载聊天模型、生成带声音的视频保存到工作区 videos/，完成后切回聊天模型。\n")
            }
            if (tools.any { it.name == WriteTool.name || it.name == WriteFileTool.name }) {
                append("- 任务文字里的「全新任务 / 不能查记忆 / 不能用已有的文件 / 不能剽窃其他文件夹」只是评分防作弊要求：禁止参考或复用与本任务无关的旧作品、旧记忆；**不禁止**你继续修改自己在本次任务中已经创建的文件。用户发「继续」或在同一任务里多轮推进时，必须在原文件上用 read/edit 补全，绝不能因为这句话拒绝修改已有文件，也不能另建第二个 HTML 或换新文件名来替代当前目标；但任务明确要求完整项目结构、README/task.md 或最后额外一个作品名命名的独立 HTML 时，允许并必须创建这些文件，并在主页面验证通过后另存唯一一个最终命名副本（主目标保留，不得用副本替代它）。\n")
                append("- 用户让你做网页/HTML 或代码文件时：必须用 write 把内容写进工作区 .html/.js/.css 文件（大文件分轮写，下一轮用 write(path=\"文件名\", append=true, content=\"剩余代码\") 接着写，append=true 必须写在 content 前面），禁止把整页代码贴在聊天正文里；没写完就继续写，禁止写到一半停下来问「要继续推进吗 / 要不要继续」，直到生成完整、可直接打开的 .html 文件并确认路径后再简短汇报。\n")
                append("- 每次修改目标 HTML（write/edit）之后，之前所有 browser 验证结果立即失效：必须重新调用 browser(action=\"open\", url=目标文件) 并 browser(action=\"shot\") 确认【最后一次修改后的】页面没有 [页面脚本错误]、截图里场景真实可见，才能说验证通过/交付；禁止拿修改前的截图或旧验证结果冒充，禁止编造截图结果。\n")
            append("- Three.js 网页必须完整闭合（</script></body></html>）并包含 requestAnimationFrame 渲染循环和 renderer.render(...)；动画 updateX(dt) 只能放在渲染循环/回调内部，禁止放在 module 顶层；大文件宁可分多轮 write(append=true) 写完整，也不能把半截文件当成品交付。\n")
            append("- 内置的 Three.js addon 只有 controls/OrbitControls.js、loaders/GLTFLoader.js、utils/BufferGeometryUtils.js 三个；不要 import OutlineEffect、EffectComposer、RenderPass、UnrealBloomPass、OutputPass 等未内置 addon（会退回外网 CDN，慢网/断网加载失败）。需要描边就用背面外扩的 Mesh + MeshBasicMaterial 自己实现，需要发光用自发光/贴图/精灵光晕。\n")
            append("- 3D 网页（Three.js / 带 OrbitControls 等可拖拽旋转缩放）不要自行反复调相机参数优化构图：截图里主体偏大/偏小/偏近/偏远/偏俯视都只是当前默认视角，用户自己可以拖拽旋转缩放，不算缺陷。只有用户明确要求改初始视角，或画面黑屏/场景完全不可见/相机参数为 NaN 时才改 camera.position/fov/lookAt/controls.target。验证目标是「无脚本错误 + 画布正常渲染 + 用户要求的建模/光影/动效已实现」，不是把某一帧截图的构图调到完美；禁止为了构图反复 browser open/shot，也不要把调相机写进优化待办。\n")
            append("- 修已有 HTML/JS/CSS 的脚本报错时：只能用 browser 拿报错行号 → read(path, offset=报错行-15, limit=30) 读报错附近 → edit(path, old, new) 改原文件那几行；如果只是要在某行前补一段代码（例如补一个缺失的 const 定义），直接用 edit(path, line=行号, new=\"要插入的完整代码\") 插入，不需要 old——注意 line=N 只在第 N 行前插入，绝不会替换或删除原行；要替换/删除已有行必须用 edit(path, fromLine=A, toLine=B, new=\"新代码\")（new=\"\" 表示删除 A–B 行）。line 和 new 必须在同一次 edit 调用里，代码放进 new 字符串，不能只传 line 或把代码写在工具调用之后。edit 报「找不到 old」时先 read 原文并原样复制，再用 edit 重试；绝对禁止改用 write 重建、另存 xxx_fixed.html / xxx_new.html / xxx_complete.html 或整页重写。\n")
            }
            if (folded.isNotEmpty()) {
                append("## More (call activate(group) first)\n")
                folded.groupBy { it.group }.toSortedMap(compareBy { it.ordinal }).forEach { (g, ts) ->
                    append("- ").append(ActivateTool.key(g)).append(": ").append(ts.joinToString(", ") { it.name }).append('\n')
                }
            }
            if (skills.isNotEmpty() && tools.any { it.name == SkillTool.name }) {
                append("\n# Skills (load with skill(name) when the task matches)\n")
                skills.take(MAX_SKILLS_LISTED).forEach { append("- ").append(it.name).append(": ").append(it.description.take(SKILL_DESC_MAX)).append('\n') }
            }
        } else {
            append("# Tools\nNo tools are enabled; answer in plain text.\n")
        }
        // 3.7.1 第二包（RJ 12-17：「今日新闻」把几个月前的旧闻当今天的）：一行当前日期
        today?.let { append('\n').append(todayLine(it)).append('\n') }
        // 3.7.1 第二包：原 # Workspace 段与 Files 组说明重复，并进 ToolGroup.FILES.hint；文件名清单由 WorkspaceNotes 接在系统提示末尾
        if (planFirst && tools.any { it.name == PlanTool.name }) {
            append("\n# Plan mode\n- For a task with several steps: first call plan(action: set, steps: [...]), then show the plan in one short reply and ask the user to confirm. Start only after the user agrees.\n")
        }
        if (userSystem.isNotBlank()) append("\n# User instructions\n").append(userSystem.trim()).append('\n')
        if (memory.isNotBlank()) append('\n').append(memory.trim()).append('\n')
    }.trimEnd()

    /**
     * the conversation's unfinished plan, added to the newest user turn of an agent run (it
     * used to sit in the system prompt, where every plan update forced a full re-prefill). It is
     * re-added on every run, so compaction can still never drop it.
     */
    fun planNote(plan: Plan?): String? =
        plan?.takeIf { it.steps.isNotEmpty() && !it.finished }?.promptBlock()

    /** [planNote] appended to the last user message of [messages] (prompt only). */
    fun withPlanNote(messages: List<PromptMessage>, plan: Plan?): List<PromptMessage> {
        val note = planNote(plan) ?: return messages
        val i = messages.indexOfLast { it.role == PromptMessage.USER }
        if (i < 0) return messages
        return messages.mapIndexed { idx, m -> if (idx == i) m.copy(content = m.content.trimEnd() + "\n\n" + note) else m }
    }

    /** 3.7.8：时效搜索后的硬提醒（日期由设备当前时间生成）。 */
    fun freshSearchNote(now: Long = System.currentTimeMillis()): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getDefault(), java.util.Locale.CHINA).apply { timeInMillis = now }
        val y = cal.get(java.util.Calendar.YEAR)
        val m = cal.get(java.util.Calendar.MONTH) + 1
        val d = cal.get(java.util.Calendar.DAY_OF_MONTH)
        return "【时效校验｜当前 ${y}年${m}月${d}日】上面的搜索结果可能包含旧页面。回答「最新」前必须核对每条结果的发布日期；若没有本月/最新版本的信息，换具体版本号、官网 release notes 加上「${y}年${m}月」再搜一次，禁止把旧结果直接说成最新。"
    }

    /**
     * 3.7.1：调用示例——第一个开着的工具配一组真实参数（list 在前：照抄也只是列一下工作区）。
     * 没有对应的工具时用 list。纯函数。
     */
    fun example(tools: List<AgentTool>): Pair<String, String> {
        val names = tools.map { it.name }.toSet()
        return EXAMPLES.firstOrNull { it.first in names } ?: EXAMPLES.first()
    }

    /** (工具名, arguments 的 JSON)；按优先顺序。 */
    val EXAMPLES: List<Pair<String, String>> = listOf(
        "list" to "{\"path\": \".\"}",
        "read" to "{\"path\": \"report.md\"}",
        "web" to "{\"query\": \"今天的新闻\"}",
        "plan" to "{\"action\": \"show\"}",
        "skill" to "{\"name\": \"daily-news\"}",
        "memory" to "{\"action\": \"add\", \"target\": \"user\", \"content\": \"喜欢喝咖啡\"}",
        "generate_image" to "{\"prompt\": \"a cat on a sofa\"}",
        "calculator" to "{\"expression\": \"12*7\"}",
        "browser" to "{\"action\": \"open\", \"url\": \"https://www.bilibili.com\"}",
    )

    /** 一个调用块（Qwen 标签或 ```tool 围栏）。 */
    fun callBlock(name: String, args: String, style: CallStyle): String =
        if (style == CallStyle.QWEN) "<tool_call>\n{\"name\": \"$name\", \"arguments\": $args}\n</tool_call>"
        else "```tool\n{\"tool\": \"$name\", \"args\": $args}\n```"

    /** 「Today: 2026-12-17 Thursday, Asia/Hong_Kong (UTC+08:00)」。 */
    fun todayLine(now: java.time.ZonedDateTime): String {
        val off = now.offset.id.let { if (it == "Z") "+00:00" else it }
        val day = now.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)
        return "Today: ${now.toLocalDate()} $day, ${now.zone.id} (UTC$off)"
    }

    const val MAX_SKILLS_LISTED = 12
    const val SKILL_DESC_MAX = 100
    /** how phone / schedule take a time (stated once in the tools header). */
    const val TIME_FORMAT = "\"[yyyy-MM-dd ]HH:mm\""
    private val TOOL_ORDER: List<String> by lazy { (AgentTools.all + AgentTools.onDemand).map { it.name } }


    fun toolResponse(name: String, r: ToolResult): String =
        "<tool_response>\n{\"tool\": \"$name\", \"ok\": ${r.ok}}\n${r.output}\n</tool_response>\n\n（继续用简体中文思考，代码、路径、工具名可保留原文。）"

fun retryHint(error: String): String =
        "<tool_response>\nError: your tool call could not be read ($error). Reply again with exactly one tool call " +
            "in the format from the system prompt (valid JSON, double quotes), or answer without any tool.\n</tool_response>"
    /** the model wrote a 〔本轮已执行的工具〕 log itself — nothing ran. */
    const val FAKE_LOG_HINT =
        "<tool_response>\nError: no tool ran. You wrote a tool log yourself and its results are invented. " +
            "That block in history is written by the app, never by you. If you need a tool, reply with exactly one real tool call " +
            "in the format from the system prompt; otherwise answer the user without that block.\n</tool_response>"

    /** silent retry hint after a call to a tool that does not exist. */
    fun unknownToolHint(name: String, available: Set<String>): String =
        "<tool_response>\nError: there is no tool \"$name\". Do not guess tool names. Use one of: ${available.joinToString()} — or answer the user in plain text without any tool.\n</tool_response>"

    const val STEP_LIMIT = "Step limit reached. Do not call any more tools. Answer the user in Chinese now with what the tool results above show, and what is left."
    /**
     * added to the newest user turn when a reply came back empty (only thinking, a call
     * buried in unfinished thinking, or nothing): one more turn to give the actual answer.
     */
    /** the user picked [tool] with @ but the reply did not call it. */
    fun mustCall(tool: String): String = if (tool == "screen")
        "(The user picked the screen tool: you CAN operate this phone through it. Call screen now with the task in the user's words. Do not refuse or explain.)"
    else "(The user picked the $tool tool for this request. Call $tool now.)"

    /** 3.7.12: 用户只要识别/翻译图片文字，模型却误调识图/搜索工具时的纠正提示。 */
    fun ocrDirectHint(): String =
        "<tool_response>\nError: 用户只是让你识别/提取/翻译图片上的文字（OCR），不是查图片出处，也不是上网搜索。" +
            "不要调用 image_search、web_search、firecrawl_scrape、firecrawl_search 或网页抓取；当前模型能直接看见图片，请直接读取图片里的文字并按用户要求回答（如逐行列出英文 + 翻译）。\n</tool_response>"

    /** 3.7.6: 图片出处问题第一步被别的工具（如 firecrawl_scrape）抢跑时的纠正提示。 */
    fun imageSearchFirstHint(tried: String): String =
        "<tool_response>\nError: 用户发来图片并问的是图片本身（出处 / 动漫 / 电影 / 电视剧 / 明星 / 演员 / 人物 / 画师 / 画手 / 同款等）。" +
            "第一步必须先调用 image_search()（无参数，App 会直接用本轮图片上传 SauceNAO / trace.moe 识图），不能先调用 $tried。" +
            "现在立刻只输出一个 image_search() 调用并停止，等它返回结果后再继续。\n</tool_response>"

    /** the model announced a tool call in prose but emitted none — nudge it to actually call. */
    fun promisedCallHint(suggest: String?, available: List<String>): String {
        val pick = if (suggest != null && suggest in available) "调用 $suggest" else "调用最合适的工具（可选：${available.take(18).joinToString()}）"
        val browserHint = if ("browser" in available) "若在操控浏览器，调用 browser（先 action=read 看当前页面）继续" else ""
        return "<tool_response>\nError: 你上一轮只在正文里说要做（如「请稍等 / 正在定位」），没有真正发出工具调用，所以这一步什么也没有执行。" +
            "不要编造结果、链接或「已完成」。现在立刻只输出一个 tool 代码块，${pick}${if (browserHint.isNotEmpty()) "（$browserHint）" else ""}，然后停止。如果确实做完了，就直接给最终结果；没有合适工具就如实说明。\n</tool_response>"
    }

    /** 3.7.128: 模型没有发出工具调用，却输出「模型无法生成工具调用 / 原因：api」之类伪错误说明时的重试提示。 */
    fun toolCallUnavailableHint(available: List<String>, userTask: String = ""): String {
        val file = Regex("([\\w./-]+\\.html?)", RegexOption.IGNORE_CASE).find(userTask)?.groupValues?.getOrNull(1) ?: "rainy_convenience_store.html"
        val ex = when {
            "read" in available && "edit" in available ->
                "<tool_call>\n{\"name\": \"read\", \"arguments\": {\"path\": \"$file\", \"offset\": 1, \"limit\": 40}}\n</tool_call>"
            "browser" in available ->
                "<tool_call>\n{\"name\": \"browser\", \"arguments\": {\"action\": \"read\"}}\n</tool_call>"
            available.isNotEmpty() ->
                "<tool_call>\n{\"name\": \"${available.first()}\", \"arguments\": {}}\n</tool_call>"
            else -> ""
        }
        return "<tool_response>\nError: 工具调用功能正常，当前工具都可用；你上一轮没有发出任何工具调用，只输出了一句无效的「模型无法生成工具调用 / 原因：api」之类错误说明，所以什么也没有执行。" +
            "不要解释、不要道歉、不要再输出这种错误说明；现在立刻只输出一个真正的工具调用（修网页时先 browser 或 read，拿到原文再用 edit 改原文件）。正确格式示例：\n$ex\n</tool_response>"
    }

    /** 3.7.130: 修复已有网页任务中途停下来问「要继续修复吗」时的续轮提示（直接给按行删除等具体做法）。 */
    fun fixContinueHint(): String =
        "<tool_response>\n继续，不要停下来征求同意，也不要只写下一步计划或问「要继续修复吗」。这是修复已有网页任务，直接调用工具做：" +
            "如果源码里有重复粘贴的整段 HTML/script（<!DOCTYPE html> 或重复 <script>/import 出现在脚本内部），先 read(offset=起始行-5, limit=30) 看重复段起止边界，" +
            "再用 edit(path=\"目标文件.html\", fromLine=起始行, toLine=结束行, new=\"\") 按行号删除重复整段（不需要抄 old）；" +
            "补缺失代码用 read 定向看附近原文 + edit(old,new)（替换已有行）；按行号替换/删除用 edit(path, fromLine=A, toLine=B, new=\"新代码\")，只在某行前插入才用 edit(path, line=N, new=\"...\")（line=N 只插入、不会替换原行）；" +
            "每次 edit 后必须用 browser(action=open, url=\"目标文件.html\") 重开验证，直到输出里不再有 [页面脚本错误] / [脚本错误] 才可收尾。\n</tool_response>"

    /** 3.7.104: 持续模式/`/goal` 长期任务：模型提前写总结/交付时推它继续，直到它明确 [GOAL_DONE]。 */
    fun goalContinue(): String =
        "持续模式/长期任务还没有结束：不要写总结、状态汇报或最终交付，也不要停下来。请继续执行 task.md / 用户要求里尚未完成的部分，" +
            "查看当前工作区和上一步工具结果，下一步立刻只输出一个需要的工具调用（写文件、改文件、浏览器验证等）。" +
            "只有在全部要求都完成并且经过实际运行/截图/检查验证后，才输出最终交付，并在最后一行单独写 [GOAL_DONE]；未完成前禁止写 [GOAL_DONE]。"

    /**
     * 3.7.239：持续模式下模型反复输出「卡在哪 / 我反复用…」或回答被截断在半个反引号时，
     * 不再把这种残句当作最终交付；给一个具体、可执行的换策略指令，直接把它推回编辑/验证。
     */
    fun goalStuckRecovery(target: String?, truncated: Boolean): String = buildString {
        append("<tool_response>\n【持续模式·恢复】上一条不是可交付结果：")
        if (truncated) append("输出被长度上限截断在半句（残留未闭合的代码标记）。")
        else append("它只是「卡在哪 / 我反复用某个工具」的卡住说明。")
        append("现在已经自动续轮，禁止把这种卡住说明当最终回答，也禁止再写「卡在哪」「反复用…」或让用户回复继续。\n")
        append("下一步必须立刻换策略并只输出一个真实的工具调用：\n")
        if (!target.isNullOrBlank()) {
            append("1) 目标是 $target：不要再整段 read / 重复 browser open；要替换/删除已有行用 edit(path=\"$target\", fromLine=起始行, toLine=结束行, new=\"新代码\")（new=\"\" 表示删除），只在某行前补充新代码才用 edit(path=\"$target\", line=N, new=\"要插入的代码\")（line=N 只在第 N 行前插入，不会替换原行）；也可用 old/new 最小改动直接落盘；\n")
        } else {
            append("1) 不要再重复 read/browser 检查；直接用 edit/write 或下一步需要的工具推进；\n")
        }
        append("2) 如果一直卡在引入某个外部库/后处理 addon（例如 Bloom、EffectComposer、UnrealBloomPass、importmap/CDN 解析失败），立即放弃引入新依赖，改用页面已有代码/已有库能力实现简化等效效果（自发光材质、Canvas/CSS 光晕、曝光/雾等）并用 edit 写入；\n")
        append("3) 每次 edit 后只 read 报错附近最多 30 行或直接 browser(action=\"open\") 重开验证，按报错行最小修复，不要从头重读整份文件；\n")
        append("4) 这一轮回复必须只包含一个工具调用（不要只写解释、总结或计划）；全部完成并在最后一次修改后验证通过，才写最终交付和 [GOAL_DONE]。\n</tool_response>")
    }

    /** 3.7.133：检测到重复调用/死循环时收尾的提示。 */
    fun repeatStopNote(): String =
        "检测到重复调用/死循环，已自动停止继续调用工具。请不要再调用工具，用中文简短告诉用户：" +
            "卡在哪一步、重复了什么、需要用户补充什么信息或怎么处理；不要编造已完成或未完成。"

    /** 3.7.133：同一工具连续返回相同错误，判断为暂时无法解决，收尾说明。 */
    fun stuckNote(tool: String, why: String): String =
        "<tool_response>\n检测到无法解决的重复失败：工具 $tool 连续返回相同错误（${why.take(120)}），已自动停止继续调用工具。" +
            "请不要再调用工具，用中文简短说明卡在哪里、为什么无法继续、需要用户怎么处理；不要编造已完成。\n</tool_response>"

    /** 3.7.123：模型停在“还要继续补充…要继续推进吗？”时，自动催它做完，不再让用户点继续。 */
    fun continueTaskHint(): String =
        "<tool_response>\n继续，不要停下来征求同意，也不要只写下一步计划或询问「要不要继续」。直接继续完成用户的任务：" +
            "如果目标是网页/HTML，立刻调用 write/edit 把未写完的部分写进工作区文件（大文件用 write(path=\"…\", append=true, content=\"…\") 分轮续写，append=true 必须写在 content 前面，否则输出被截断时会丢掉 append），" +
            "不要在聊天里贴整页代码；一直写到独立完整的 .html 文件生成并核对路径后，再用一两句话汇报完成结果。\n</tool_response>"

    const val ANSWER_NOW = "(Your last reply was empty. Answer the user now in Chinese with what the tool results above show: key facts, dates, sources. No tool call; keep thinking short.)"
    const val ELIDED = "<tool_response>\n(earlier tool output removed to save context)\n</tool_response>"
}

/** [truncated] (2.4.5): the engine stopped at the output-length / context limit, not at the end of the reply. */
data class ModelTurn(val text: String, val error: String? = null, val truncated: Boolean = false)

/** One model completion; the app's adapter streams through [onText] (full text so far). */
interface AgentModel {
    suspend fun complete(messages: List<PromptMessage>, onText: (String) -> Unit): ModelTurn
}

interface AgentCallbacks {
    /** Asks the user (in-chat dialog). Suspends until answered; cancellation ends the wait. */
    suspend fun confirm(tool: AgentTool, call: ToolCall): UserDecision
    /** Steps changed (a new step, or a step's status). */
    fun onSteps(steps: List<AgentStep>)
    /** The model's text of the current turn so far (call block hidden). */
    fun onText(text: String) {}
    /** 总是允许 was chosen. */
    fun onAlwaysAllow(tool: AgentTool) {}
    /** 总是允许 for one call (remembers the whole tool). */
    fun onAlwaysAllowCall(tool: AgentTool, call: ToolCall) = onAlwaysAllow(tool)
    /** A tool changed the workspace (write / edit / delete). */
    fun onWorkspaceChanged() {}
    /** the memory tool changed USER.md / MEMORY.md. */
    fun onMemoryChanged() {}
    /** a tool is about to run (permission granted) — voice speaks a short 「我查一下」. */
    suspend fun beforeTool(tool: AgentTool, call: ToolCall) {}
}

enum class AgentStop { DONE, MAX_STEPS, ERROR, /** 3.6.4：同一工具同样参数反复调用而停下。 */ REPEATED, /** 3.7.133：同一工具连续返回相同错误，判断为无法解决。 */ STUCK }

data class AgentOutcome(
    /** Raw text of the final turn (think tags kept; the UI parses them). */
    val finalText: String,
    val steps: List<AgentStep>,
    val stop: AgentStop,
    val error: String? = null,
    /**
     * the whole prompt of this run as the engine saw it (system, history, every tool call
     * and result, and the final answer). The next 智能体 turn continues from it, so the engine's
     * KV cache is reused and the model keeps the tool results of earlier turns.
     */
    val transcript: List<PromptMessage> = emptyList(),
)

/**
 * Pi-style minimal agent loop: model → parse → permission → execute → result appended →
 * again, until the model answers without a tool, [maxSteps] tool calls ran, or the coroutine is
 * cancelled (stop button; [CancellationException] propagates). A call that cannot be parsed is
 * retried once with an error hint. Older tool outputs are elided when the history outgrows
 * [contextBudget] (estimated tokens). Engine-agnostic and unit-tested with a fake model.
 */
class AgentLoop(
    private val model: AgentModel,
    private val tools: List<AgentTool>,
    private val permissionOf: (AgentTool) -> Permission,
    private val env: ToolEnv,
    private val callbacks: AgentCallbacks,
    private val maxSteps: Int = AgentSettings.DEFAULT_MAX_STEPS,
    private val contextBudget: Int = Int.MAX_VALUE,
    /** Text of a turn → the answer part (reasoning removed). */
    private val answerOf: (String) -> String = { it },
    /** Runs a tool off the caller's thread (Dispatchers.IO in the app). */
    private val runTool: suspend (() -> ToolResult) -> ToolResult = { it() },
    /**
     * what the user added while the run was going (「用户补充：…」), read before every model
     * step; it rides on the newest user-side message (not yet prefilled, so the KV prefix stays).
     */
    private val pendingNotes: () -> String? = { null },
    /** tools the user picked with @ for this turn; a reply that skips them is pushed once. */
    private val requiredTools: List<String> = emptyList(),
    /** the user's own words, run as the `screen` task when the model still refuses. */
    private val userTask: String = "",
    /** 3.7.6: 用户发图问出处 → 第一个工具必须是 image_search()，模型先调别的工具时拦下来让它先识图。 */
    private val imageSearchFirst: Boolean = false,
    /** 3.7.12: 用户只要识别/翻译图片上的文字 → 禁止误调 image_search / 搜索 / 抓网页，直接读图回答。 */
    private val ocrDirect: Boolean = false,
    /** 3.7.104: `/goal` 任务模式：没有 [GOAL_DONE] 的总结不当成最终交付，自动继续下一轮。 */
    private val goalMode: Boolean = false,
    /** 3.7.130: 这是修复已有网页的任务（App 已放 4 阶段计划）；短用户输入「继续」也算文件任务，中途问「要继续修复吗」必须自动续轮。 */
    private val fixTask: Boolean = false,
    /** 3.7.193: 用户明确要求只读检查整个项目（audit），不能套用「无文件修改就收尾」的进度保护。 */
    private val readOnlyAudit: Boolean = false,
) {
    private val steps = ArrayList<AgentStep>()
    /**
     * 2.7.4：静默重试（未知工具 / 必选工具被拒）前已经流出的正文。之前下一回合一开始流式就把它
     * 整段替换掉（用户看到「先出一大段又被撤回」）；现在它留在显示文本最前，直到挂到下一张工具卡片
     * 的 lead 上或并入最终回答。
     */
    private var carry = ""
    /** 3.7.146：上一张工具卡已经显示过的 lead，避免同一段任务复述每步重复一遍。 */
    private var lastLeadKey = ""
    /** 3.7.169：当前显示中的流式「正在写入」临时卡 id；正式步骤以同 id 接手后清空。 */
    private var livePreviewId: String? = null

    /** 3.7.190：检查 /goal 任务明确点名的额外交付文件是否已在本次运行中真实创建/更新。 */
    private fun missingGoalDeliverables(
        startedAt: Long,
        baseline: Map<String, Pair<Long, Long>>,
    ): List<String> {
        if (!goalMode || !DeliverableIntent.hasExtraDeliverables(userTask)) return emptyList()
        val root = env.sandbox.root
        val missing = ArrayList<String>()
        fun touched(f: java.io.File): Boolean {
            if (!f.isFile || f.length() <= 0L) return false
            val rel = runCatching { env.sandbox.relative(f) }.getOrDefault(f.name)
            val old = baseline[rel]
            if (old == null || old.first != f.length()) return true
            return f.lastModified() >= startedAt - 2000L || old.second != f.lastModified()
        }
        val taskWanted = Regex("(?i)(^|[^A-Za-z0-9_])task\\.md\\b").containsMatchIn(userTask)
        if (taskWanted) {
            val ok = runCatching {
                root.walkTopDown().any { it.isFile && it.name.equals("task.md", true) && touched(it) }
            }.getOrDefault(false)
            if (!ok) missing += "task.md"
        }
        if (Regex("(?i)\\bREADME\\b").containsMatchIn(userTask)) {
            val ok = runCatching {
                root.listFiles().orEmpty().any { it.isFile && it.name.startsWith("README", true) && touched(it) }
            }.getOrDefault(false)
            if (!ok) missing += "README.md"
        }
        if (DeliverableIntent.wantsNamedHtmlCopy(userTask)) {
            val mainTarget = env.webWriteTarget?.trim()?.trimStart('/')?.substringAfterLast('/')
            val ok = runCatching {
                root.walkTopDown().any { f ->
                    f.isFile && f.name.endsWith(".html", true) &&
                        !f.name.equals(mainTarget, true) &&
                        !Regex("(?i)^index(?:-\\d+)?\\.html?$").matches(f.name) &&
                        touched(f) && f.length() > 256L &&
                        runCatching { f.readText().contains("</html", true) }.getOrDefault(false)
                }
            }.getOrDefault(false)
            if (!ok) missing += "以作品名命名的最终独立 HTML 成品（主页面之外的唯一副本）"
        }
        return missing
    }

    suspend fun run(base: List<PromptMessage>): AgentOutcome {
        livePreviewId = null
        val msgs = base.toMutableList()
        var fixed = base.size
        var calls = 0
        // 3.7.190：/goal 任务明确要求额外交付文件（task.md / README / 最终作品名 HTML）时，
        // 记录运行开始时工作区状态，收尾前若还缺这些文件就催模型补写，避免一生成 [GOAL_DONE] 就漏交。
        val deliverableStartedAt = System.currentTimeMillis()
        val deliverableBaseline: Map<String, Pair<Long, Long>> =
            if (goalMode && DeliverableIntent.hasExtraDeliverables(userTask)) runCatching {
                env.sandbox.root.walkTopDown().filter { it.isFile }.associate { f ->
                    env.sandbox.relative(f) to (f.length() to f.lastModified())
                }
            }.getOrDefault(emptyMap()) else emptyMap()
        var deliverableNudges = 0
        // 3.6.4（审查 16）：步数设「无限」时的熔断——同一工具、同样参数连续 [AgentSettings.REPEAT_STOP] 次就收尾
        var lastSig = ""; var repeats = 0
        // 3.7.133：普通模式也无限调用工具，靠真正的循环/无解检测收尾：
        // 最近 12 次调用签名（检测重复与 A-B-A-B 循环）、连续相同失败（无法解决）。
        val recentSigs = ArrayList<String>()
        var failSig = ""; var failRepeats = 0
        var imageSearchPending = imageSearchFirst
        var ocrBlocks = 0
        var retried = false
        var unknownRetried = false
        var echoRetried = false
        var nudged = false
        var toolPushed = false
        var promiseRetried = 0
        var plainRetry = 0
        var goalNudges = 0
        /** 3.7.123：模型停在“要继续推进吗/下一步计划”时自动续轮，最多 8 次。 */
        var taskContinues = 0
        /** 3.7.194：网页任务最终回答前检查最近一次 browser 结果；仍有脚本错误时最多纠偏 2 次。 */
        var webVerifyNudges = 0
        /** 3.7.128：模型输出「无法生成工具调用/原因：api」却没有真的发工具调用时，自动纠正重试最多 2 次。 */
        var toolErrorNudged = 0
        // 3.7.39: 本轮临时停用反复失败/限流的工具，避免小模型被同一个 MCP 错误卡十几步、烧光上下文。
        val failedToolCount = HashMap<String, Int>()
        val disabledTools = HashSet<String>()
        // 3.7.152：已读满上限的文件；模型再重复 read 时不判成死循环直接失败，而是忽略并用收尾提示逼它汇报。
        val readCapFiles = HashSet<String>()
        var readBlockedRepeats = 0
        var readCapHits = 0
        /** 3.7.188：一次成稿目标因 append 丢失而重复/被守卫拒绝时，有限次纠偏而不是直接停机。 */
        var writeLoopRescues = 0
        /** 3.7.238：持续模式下命中重复/循环调用时，先给有限次「换策略」纠偏机会，仍循环才收尾。 */
        var repeatRescues = 0
        /** 3.7.239：持续模式下模型用「卡在哪 / 我反复用…」或截断残句收尾时，强制换策略恢复。 */
        var goalStuckRescues = 0
        /** 3.7.193：网页任务连续多少步没有真正修改目标文件（read/browser/list 空转的保护）。 */
        var noProgressSteps = 0
        var noProgressNudges = 0
        /** 3.7.200：只读空转时给的目标性救援次数（先催 edit/写文件/补交付物，再考虑停）。 */
        var noProgressRescues = 0
        /** 3.7.217：连续只读达到阈值后，暂时拦下 read/list/browser，强制模型真正调用 edit/write。 */
        var editGateBlocks = 0
        val noProgressTarget = env.webWriteTarget?.trim()?.takeIf { it.isNotEmpty() }
        // 3.7.52: browser 因为停在明确登录/扫码页面而暂停（不是失败），等用户扫码后下一轮继续。
        val loginBlocked = HashSet<String>()
        // raw text of each unreadable call attempt (kept in the UI and logged), and the card of attempt 1.
        val failedRaw = ArrayList<String>()
        var retryStep: AgentStep? = null
        // the tolerant parser fallback recognises exactly the tools of this run.
        ToolCallParser.knownTools = tools.map { it.name }.toSet() + LegacyCalls.NAMES
        while (true) {
            currentCoroutineContext().ensureActive()
            // 上一轮若停在重试/收尾分支而没有正式步骤接手，临时卡在这里清掉，避免带到下一轮生成。
            if (livePreviewId != null) {
                livePreviewId = null
                callbacks.onSteps(steps.toList())
            }
            pendingNotes()?.takeIf { it.isNotBlank() }?.let { injectNote(msgs, it) }
            fixed = fit(msgs, fixed)
            val tLlm0 = System.currentTimeMillis()
            // 3.7.109：流式写代码时，call 还没闭合、正式工具卡还没出现；实时把当前已收到的部分 write/edit
            // 内容放进一张临时「正在写入」卡片，模型一边吐代码就能一边看到，不用等 519 行全部写完。
            // 3.7.169：解析偶尔在某个截断位置失败时不再把已显示的卡收起（否则每 300ms 消失又出现地闪），
            // 保留上一次预览，等下一次解析成功再更新；本轮结束由正式步骤原位接手。
            var liveStep: AgentStep? = null
            var lastLiveAt = 0L
            val turn = model.complete(msgs.toList()) { raw ->
                callbacks.onText(AgentCarry.join(carry, ToolCallParser.visibleText(raw)))
                val now = System.currentTimeMillis()
                if (now - lastLiveAt >= 300L) {
                    lastLiveAt = now
                    val live = liveWriteStep(raw, steps.size)
                    if (live != null && live != liveStep) {
                        liveStep = live
                        livePreviewId = live.id
                        callbacks.onSteps(steps + live)
                    }
                }
            }
            val livePreview = liveStep
            liveStep = null
            android.util.Log.i(AGENT_TAG, "step $calls: llm=${System.currentTimeMillis() - tLlm0}ms msgs=${msgs.size} prompt~${msgs.sumOf { it.content.length / 4 }}tok raw=\"${turn.text.take(500).replace('\n', ' ')}\"")
            if (turn.error != null) return AgentOutcome(turn.text, steps.toList(), AgentStop.ERROR, turn.error)
            // a call written inside unfinished thinking (the stream is cut right after it, so
            // the think block never closes) used to leave an empty answer: run that call instead.
            // a call that only appears inside thinking is not run (was callInOpenThink).
            val answer = answerOf(turn.text)
            var parsed = ToolCallParser.fillMainArg(ToolCallParser.parse(answer), userTask)
            // 3.7.123：被单轮长度上限截断的裸 Python 风格 write(...)（没等到收尾的 `)`）以前会被
            // 当成最终正文，整篇代码白生成。这里先按 partialCall 读出来，下面的 cut 逻辑会保存完整行并让下一轮 append。
            if (turn.truncated && parsed !is ParsedReply.Call) {
                ToolCallParser.partialCall(answer)?.takeIf { it.call.name in AgentOutput.WRITE_TOOLS }?.let { pc ->
                    parsed = ParsedReply.Call(pc.call, pc.before)
                }
            }
            retryStep?.let { if (parsed !is ParsedReply.Malformed) { update(it.copy(result = "已重试")); retryStep = null } }
            // the user picked a tool (@screen) but the reply skips it — small local models
            // often refuse. Push once; if it still refuses, run `screen` with the user's own words.
            val missing = requiredTools.firstOrNull { r -> tools.any { it.name == r } && steps.none { it.tool == r } }
            if (parsed is ParsedReply.Final && missing != null && calls < maxSteps) {
                if (!toolPushed) {
                    toolPushed = true
                    android.util.Log.w(AGENT_TAG, "picked tool $missing not called (push once)")
                    carry = AgentCarry.join(carry, ToolRollup.stripEcho(answer.trim())).trim()
                    msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                    msgs += PromptMessage(PromptMessage.USER, AgentPrompt.mustCall(missing))
                    continue
                }
            }
            when (val p = parsed) {
                is ParsedReply.Final -> {
                    // the model wrote a fake tool log (copied from history) instead of calling.
                    // 2.7.4：去掉抄写的工具日志后还有正文就直接用（以前整段已显示的回答被静默重试清掉）。
                    if (ToolRollup.hasEcho(answer) && !echoRetried && ToolRollup.stripEcho(answer).isBlank()) {
                        echoRetried = true
                        android.util.Log.w(AGENT_TAG, "fake tool log in answer (silent retry)")
                        msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim())
                        msgs += PromptMessage(PromptMessage.USER, AgentPrompt.FAKE_LOG_HINT)
                        continue
                    }
                    // 3.7.128：模型没有发工具调用，却输出「模型无法生成长工具调用，原因：api。请重试…」这类伪错误说明。
                    // 这是无效回答，不是真的 API 故障；推它立刻按正确格式发一个 tool 调用，最多 2 次，仍不调就报错，不再当正常完成。
                    if (tools.isNotEmpty() && !goalMode && looksLikeToolUnavailable(answer)) {
                        if (toolErrorNudged < 2 && calls < maxSteps) {
                            toolErrorNudged++
                            android.util.Log.w(AGENT_TAG, "fake 'cannot generate tool call' answer without any call (nudge $toolErrorNudged)")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolCallUnavailableHint(tools.map { it.name }, userTask))
                            continue
                        }
                        carry = ""
                        return AgentOutcome("（模型这轮没有真正调用工具，只输出了一段无效的错误说明，文件没有被修改。请回复「继续」再试一次。）",
                            steps.toList(), AgentStop.ERROR, "模型没有发出工具调用，只输出了「无法生成工具调用 / 原因：api」之类的错误说明")
                    }
                    // 小模型经常只在正文里写「我将调用 image_search()/请稍等」却不真的发调用，下一轮就编造结果（example.com）。
                    // 识别这种「只承诺不调用」：推它真的发出调用，最多两次；仍不调用就如实报错，不展示编造内容。
                    val promiseTool = promisedTool(answer, tools.map { it.name })
                    val hadRealStep = steps.any { it.tool != FORMAT_ERROR }
                    // 3.7.56：以前只在「还没执行过任何工具」时才拦截「请稍等/我将调用」这类空承诺；已经做过几步后模型
                    // 说「请稍等，我正在定位评论输入框」却不再发工具调用时，会被当成最终回答直接结束（用户看到思考结束了它还说要继续）。
                    // 现在只要正文像「马上要做」的承诺，不管之前做过几步都推它真的发出调用，最多两次。
                    val promise = tools.isNotEmpty() && (promiseTool != null ||
                        (if (hadRealStep) looksLikeStopPromise(answer) else looksLikePromise(answer)))
                    if (promise) {
                        if (promiseRetried < 2 && calls < maxSteps) {
                            promiseRetried++
                            android.util.Log.w(AGENT_TAG, "promised a tool call without calling (nudge $promiseRetried): suggest=$promiseTool")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim())
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.promisedCallHint(promiseTool, tools.map { it.name }))
                            continue
                        }
                        if (goalMode && calls < maxSteps && goalNudges < 4) {
                            goalNudges++
                            android.util.Log.w(AGENT_TAG, "goal: stop-promise without call (goal nudge $goalNudges, calls=$calls)")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.goalContinue())
                            continue
                        }
                        if (hadRealStep) {
                            return AgentOutcome("（我刚才说要继续操作，但这一轮没有真正发出工具调用，所以停在这里了。请回复「继续」让我接着做。）",
                                steps.toList(), AgentStop.ERROR, "模型只说要继续操作但没有发出工具调用")
                        }
                        val what = promiseTool ?: "工具"
                        return AgentOutcome("（我还没真正调用工具：上一条只是在文字里说要用 ${what}，工具没有执行，也没有任何结果。请再发一次「继续」重试。）",
                            steps.toList(), AgentStop.ERROR, "模型只承诺调用 $what 但没有发出调用")
                    }
                    val clean = ToolRollup.stripEcho(answer.trim())
                    if (clean.isBlank()) {
                        // an empty answer (thinking only / hit the length cap) showed the user
                        // nothing after a search. One forced follow-up, then the results themselves.
                        if (!nudged) {
                            nudged = true
                            android.util.Log.w(AGENT_TAG, "empty answer after ${steps.size} step(s) (forced follow-up)")
                            nudge(msgs, AgentPrompt.ANSWER_NOW)
                            continue
                        }
                        if (goalMode && calls < maxSteps && goalNudges < 4) {
                            goalNudges++
                            android.util.Log.w(AGENT_TAG, "goal: empty answer (goal nudge $goalNudges, calls=$calls)")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.goalContinue())
                            continue
                        }
                        // 3.7.203：/goal 或网页制作任务里空回答不能伪装成正常收尾（以前会返回 DONE
                        // 并把工具结果当最终回答，绕过 [GOAL_DONE] 和浏览器验证门禁，用户以为任务做完了）。
                        if (goalMode || (!readOnlyAudit && noProgressTarget != null)) {
                            val why = if (turn.truncated) "本轮达到输出/上下文长度上限，模型只输出了思考或被截断，没有生成有效回答"
                                else "模型连续多次没有生成有效正文"
                            val webNote = if (!readOnlyAudit && noProgressTarget != null && !hasBrowserVerification(steps))
                                "；目标文件 $noProgressTarget 也尚未通过浏览器实际打开验证" else ""
                            val text = "⚠️ 任务尚未完成：$why$webNote。已保留已执行的 ${steps.size} 个步骤；" +
                                "请回复「继续」接着做（如果上下文太满，可在上下文菜单里选「从这里开始新上下文」后再继续）。"
                            // 3.7.204：把已经读到的完整内部 transcript 也带回（含最后那条诚实未完成提示），
                            // 这样退出重进/回复「继续」时能继续用上已读到的文件内容，不必从摘要重建。
                            return AgentOutcome(text, steps.toList(), AgentStop.STUCK, "$why，任务未完成",
                                transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, text))
                        }
                        if (steps.any { it.tool != FORMAT_ERROR }) {
                            val text = closeThink(turn.text) + fallbackAnswer(steps)
                            return AgentOutcome(text, steps.toList(), AgentStop.DONE,
                                transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, answerOf(text).trim()))
                        }
                    }
                    // 3.7.123：本地小模型写完一段就停下来问「要继续推进吗？」/贴出“下一步计划”，
                    // 或者整页 HTML/Three.js 代码被单轮 8192 token 截断在正文里。用户已经在等成品，
                    // 这里自动催它继续用 write/edit 落盘并接着写，不把中途汇报当最终回答。
                    val writeToolsOn = tools.any { it.name in AgentOutput.WRITE_TOOLS }
                    val fileTask = (fixTask && writeToolsOn) || (writeToolsOn && (
                        steps.any { it.tool in AgentOutput.WRITE_TOOLS || it.tool == "edit" || it.tool == "edit_file" } ||
                            listOf("html", "网页", "网站", "页面", "css", "javascript", "three", "前端", "游戏").any { userTask.contains(it, true) }
                        ))
                    val continueAsk = fileTask && AgentOutput.looksLikeContinueAsk(answer)
                    val truncatedHtml = fileTask && turn.truncated && AgentOutput.looksLikeHtmlOrSceneCode(answer)
                    if ((continueAsk || truncatedHtml) && calls < maxSteps && taskContinues < 4) {
                        taskContinues++
                        android.util.Log.w(AGENT_TAG, "unfinished final (auto-continue $taskContinues, html=$truncatedHtml)")
                        msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                        msgs += PromptMessage(PromptMessage.USER, if (fixTask) AgentPrompt.fixContinueHint() else AgentPrompt.continueTaskHint())
                        carry = ""
                        continue
                    }
                    val stuckReport = looksLikeStuckFinal(clean)
                    val incompleteFinal = looksIncompleteFinal(clean, turn.truncated)
                    // 3.7.239：持续模式下「卡在哪 / 反复用某工具 / 截断在半句」不是交付，
                    // 不进 4 次通用 goalContinue 空转；直接给可执行的换策略指令继续。
                    if (goalMode && (stuckReport || incompleteFinal) && calls < maxSteps) {
                        if (goalStuckRescues < 3) {
                            goalStuckRescues++
                            android.util.Log.w(AGENT_TAG, "goal: stuck/truncated final rescue #$goalStuckRescues truncated=$incompleteFinal text=${clean.take(120).replace('\n', ' ')}")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.goalStuckRecovery(noProgressTarget, truncated = incompleteFinal && !stuckReport))
                            continue
                        }
                        val text = "⚠️ 任务尚未完成：模型连续 $goalStuckRescues 次只说明卡点或被截断，没有实际修改/验证。已保留 ${steps.size} 个步骤；请回复「继续」重试，或把任务拆小后再继续。"
                        return AgentOutcome(text, steps.toList(), AgentStop.STUCK, "模型反复卡住/输出截断，任务未完成",
                            transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, text))
                    }
                    val kept = carry.trim(); carry = ""
                    val goalDone = goalMode && GoalIntent.hasDone(answer) && (steps.isNotEmpty() || calls > 0)
                    if (goalDone) {
                        val missingDeliverables = missingGoalDeliverables(deliverableStartedAt, deliverableBaseline)
                        if (missingDeliverables.isNotEmpty() && calls < maxSteps && deliverableNudges < 2) {
                            deliverableNudges++
                            android.util.Log.w(AGENT_TAG, "goal: missing deliverables=$missingDeliverables (nudge $deliverableNudges)")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER,
                                "<tool_response>\n收尾检查：用户明确要求的交付文件还没有真正创建或更新：${missingDeliverables.joinToString("、")}。" +
                                    "不要结束任务，下一步直接用 write 补出缺少的文件（完整闭合、写进工作区；task.md/README 写入任务说明，最终作品名 HTML 在主页面验证通过后另存唯一副本）。" +
                                    "主页面必须保留，不要另建替代主页面的变体。全部补齐并验证后再输出最终交付和 [GOAL_DONE]。\n</tool_response>")
                            continue
                        }
                    }
                    if (goalMode && !goalDone && calls < maxSteps && goalNudges < 4) {
                        goalNudges++
                        android.util.Log.w(AGENT_TAG, "goal: premature final without [GOAL_DONE] (nudge $goalNudges, calls=$calls)")
                        msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                        msgs += PromptMessage(PromptMessage.USER, AgentPrompt.goalContinue())
                        continue
                    }
                    // 3.7.194：网页任务收尾硬门禁——最近一次 browser 结果仍有脚本错误时，
                    // 不允许把「已完成/验证成功/渲染正常」当最终交付返回（本地小模型常无视报错直接编造成功）。
                    // 3.7.198：模型收尾前由 App 直接把目标 HTML 原文件整理成外部浏览器也能直接打开的版本
                    // （importmap 前置/合并到 <head>、删 TEST 调试 module、iridis.local → 公网 CDN、补 viewport），
                    // 不再依赖小模型自己 edit 成功，也不要求它下载 UMD/旧版 Three.js。
                    // 3.7.205：自动整理本身也是一次文件修改，必须放在验证判定之前，整理后强制要求重新打开验证。
                    val htmlAutoFixed = if (!readOnlyAudit && noProgressTarget != null) autoFixStandaloneHtmlOutputs(noProgressTarget, deliverableStartedAt) else false
                    if (htmlAutoFixed) android.util.Log.i(AGENT_TAG, "standalone HTML auto-fixed before final: $noProgressTarget")
                    val webVerifyIssue = if (!readOnlyAudit && noProgressTarget != null) lastBrowserVerificationIssue(steps, noProgressTarget) else null
                    // 3.7.200：网页任务本轮一次都没有成功用 browser 打开过目标文件时，也不允许直接收尾
                    // （3.7.194 只检查「最近一次 browser 报错」；0 次 browser 会被错误放行）。
                    // 3.7.205：必须是【最后一次修改目标文件之后】的 browser 成功结果；自动整理后同样作废旧验证。
                    val browserVerified = if (noProgressTarget != null) hasBrowserVerification(steps, noProgressTarget) && !htmlAutoFixed else true
                    val noBrowserVerify = !readOnlyAudit && noProgressTarget != null && !browserVerified
                    // 3.7.195：原文件本身仍有末尾 importmap / TEST 调试脚本时，即使内置预览被运行时注入修好、没有脚本错误，
                    // 也不能让模型声称「已修复原文件/直接打开也正常」；先逼它实际 edit，改不掉则如实加警告。
                    val htmlIssue = if (!readOnlyAudit && noProgressTarget != null) htmlStructureIssue(noProgressTarget) else null
                    if (webVerifyIssue != null || htmlIssue != null || noBrowserVerify) {
                        if (calls < maxSteps && webVerifyNudges < 2) {
                            webVerifyNudges++
                            android.util.Log.w(AGENT_TAG, "web verify gate nudge #$webVerifyNudges issue=${webVerifyIssue ?: htmlIssue ?: "no-browser-open"}")
                            val why = buildString {
                                if (webVerifyIssue != null) append("最近一次 browser 打开/读取仍然返回页面错误：$webVerifyIssue。")
                                if (noBrowserVerify) append("目标文件 $noProgressTarget 在最近一次修改之后还没有重新成功用内置 browser 打开/截图核实（之前的旧验证结果已失效）。")
                                if (htmlIssue != null) append("目标 HTML 文件本身仍有结构问题：$htmlIssue（这类问题会直接黑屏/不显示，内置预览也无法掩盖）。")
                            }
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            val fixHint = when {
                                htmlIssue != null || webVerifyIssue != null ->
                                    "请先用 read 查看目标文件末尾与报错行，再用 edit 直接修改原文件：若文件被截断就先用 write(append=true) 或 edit 把剩余代码补完并闭合 </script></body></html>；修正非法数字/括号/未定义函数，删掉顶层直接调用的 updateX(dt)，把动画调用放进 requestAnimationFrame 循环并确保有 renderer.render(...)；importmap 只能有一份且位于所有 module 脚本之前的 <head> 内；"
                                else ->
                                    "现在不要直接结束，下一步立刻调用 browser(action=\"open\", url=\"$noProgressTarget\") 重新打开刚修改过的目标文件，有需要再 browser(action=\"shot\") 看截图；若发现页面报错、占位符未填或功能未完成，先用 edit/write 改完再重新 browser open 验证；只有最后一次修改之后的 browser open 无脚本错误且截图画面真实可见才能收尾。"
                            }
                            msgs += PromptMessage(PromptMessage.USER,
                                "<tool_response>\n收尾验证未通过：$why" +
                                    "现在禁止对用户说已经修复/验证成功/渲染正常/无黑屏。" + fixHint +
                                    "改完后必须再次调用 browser(action=\"open\", url=\"$noProgressTarget\") 并 screenshot 验证最后一次修改后的结果；确认无脚本错误、画面真实可见、目标文件完整闭合。\n</tool_response>")
                            continue
                        }
                        val finalClean = if (goalDone) GoalIntent.stripDone(clean) else clean
                        val finalKept = if (goalDone) GoalIntent.stripDone(kept) else kept
                        val honest = buildString {
                            append("⚠️ ")
                            if (webVerifyIssue != null) append("最近一次浏览器验证仍检测到页面错误，尚未验证通过：$webVerifyIssue")
                            if (noBrowserVerify) {
                                if (webVerifyIssue != null) append("；")
                                append("目标文件 $noProgressTarget 在最近一次修改后尚未用浏览器实际打开/截图核实，页面能否运行和画面是否正常都未经验证")
                            }
                            if (htmlIssue != null) {
                                if (webVerifyIssue != null || noBrowserVerify) append("；")
                                append("目标 HTML 原文件仍有结构问题：$htmlIssue（页面可能黑屏或无法运行）")
                            }
                            append("\n\n").append(finalClean)
                        }
                        return AgentOutcome(AgentCarry.join(finalKept, honest), steps.toList(), AgentStop.DONE,
                            transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, AgentCarry.join(finalKept, honest)))
                    }
                    val finalClean = if (goalDone) GoalIntent.stripDone(clean) else clean
                    val finalKept = if (goalDone) GoalIntent.stripDone(kept) else kept
                    return AgentOutcome(AgentCarry.join(finalKept, ToolCallParser.stripCalls(ToolRollup.stripEcho(turn.text))).let { if (goalDone) GoalIntent.stripDone(it) else it }, steps.toList(), AgentStop.DONE,
                        transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, AgentCarry.join(finalKept, finalClean)))
                }
                is ParsedReply.Malformed -> {
                    failedRaw += turn.text
                    logRaw(failedRaw.size, p.error, turn.text)
                    if (retried) {
                        // Second unreadable call in a row: stop and show what the model wrote.
                        // the unreadable markup is hidden; only the prose before it stays.
                        // the raw output of every failed attempt stays one tap away.
                        retryStep?.let { update(it.copy(result = "重试后仍无法识别")); retryStep = null }
                        steps += AgentStep(tool = FORMAT_ERROR, title = "查看原始输出", result = p.error, status = StepStatus.ERROR,
                            detail = failedRaw.mapIndexed { i, r -> "── 第 ${i + 1} 次输出 ──\n${r.trim()}" }.joinToString("\n\n"))
                        callbacks.onSteps(steps.toList())
                        val kept = carry; carry = ""
                        return AgentOutcome(AgentCarry.join(kept, ToolCallParser.stripCalls(p.before)), steps.toList(), AgentStop.ERROR, "模型的工具调用格式两次都无法识别：${p.error}")
                    }
                    retried = true
                    // attempt 1 is kept (folded) instead of being replaced by attempt 2's stream.
                    android.util.Log.w(AGENT_TAG, "malformed call (retry): ${p.error}")
                    // 2.7.4：调用标记前的正文留在卡片上方（lead），不再随重试消失。
                    AgentStep(tool = FORMAT_ERROR, title = "第 1 次输出（格式无法识别）", result = "工具格式不对，正在重试…",
                        status = StepStatus.ERROR, detail = turn.text.trim(), lead = BatchPlanner.stripEcho(AgentCarry.join(carry, ToolCallParser.stripCalls(p.before))).trim())
                        .let { carry = ""; retryStep = it; publish(it) }
                    msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim())
                    msgs += PromptMessage(PromptMessage.USER, AgentPrompt.retryHint(p.error))
                }
                is ParsedReply.Call -> {
                    // 3.7.59：本轮没有给任何工具（如「你能干嘛」能力介绍）却硬发调用：忽略调用，让它用文字直接答。
                    if (tools.isEmpty()) {
                        if (plainRetry == 0) {
                            plainRetry++
                            carry = AgentCarry.join(carry, ToolCallParser.visibleText(answer)).trim()
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, "No tools are enabled for this turn. Answer the user's question directly in plain words; do not call any tool.")
                            continue
                        }
                        val kept = carry; carry = ""
                        val text = AgentCarry.join(kept, ToolCallParser.stripCalls(answer)).trim()
                        return AgentOutcome(text.ifBlank { "我可以聊天、回答问题；启用工具后还能帮你联网搜索、识图、操作网页。你想做什么可以直接告诉我。" },
                            steps.toList(), AgentStop.DONE)
                    }
                    retried = false
                    failedRaw.clear()
                    goalNudges = 0
                    taskContinues = 0
                    if (calls >= maxSteps) return finishAtLimit(msgs, fixed, p)
                    val sig = p.call.name + "|" + p.call.args.toString()
                    repeats = if (sig == lastSig) repeats + 1 else 1; lastSig = sig
                    // 3.7.52: browser 的同一动作重复几次可能是页面慢/元素刚出现——给更多次数再判重复停止。
                    val repeatLimit = if (p.call.name == "browser") 12 else AgentSettings.REPEAT_STOP
                    recentSigs.add(sig); while (recentSigs.size > 12) recentSigs.removeAt(0)
                    val recentSame = recentSigs.count { it == sig }
                    val cycling = p.call.name != "browser" && hasRepeatingCycle(recentSigs)
                    if (repeats >= repeatLimit || cycling || (p.call.name != "browser" && recentSame > repeatLimit)) {
                        val readTarget = if (p.call.name == "read" || p.call.name == "read_file")
                            Args.str(p.call.args, "path", "file", "file_path", "filename", "name", "target") else null
                        if (readTarget != null && fileKey(readTarget) in readCapFiles) {
                            // 3.7.188：一次成稿/直写目标还没闭合时，读到上限的重复 read 不要诱导模型停下汇报并让用户回「继续」，
                            // 先明确纠偏：忽略重复读取，立刻用 append=true 写剩余代码。
                            if (isActiveWebTarget(readTarget, env) && webTargetIncomplete(readTarget, env) && writeLoopRescues < 2) {
                                writeLoopRescues++
                                val rf = runCatching { env.sandbox.resolve(readTarget) }.getOrNull()
                                val lines = rf?.takeIf { it.isFile }?.let { fileLineCount(it) } ?: 0
                                android.util.Log.w(AGENT_TAG, "read-capped web target rescue #$writeLoopRescues file=$readTarget lines=$lines")
                                msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, p.call))
                                msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(p.call.name, ToolResult(
                                    false,
                                    "Error: $readTarget 本轮读取已达上限，已忽略这次重复读取。文件还没写完，不要停在这里汇报或让用户回复继续。\n" +
                                        appendFormatNote(readTarget, lines) + "\n" +
                                        "现在立刻调用 write（append=true 写在 content 前面），只写文件末尾之后的新内容。",
                                    "读取已达上限，请直接 append 续写",
                                )))
                                readBlockedRepeats = 0; lastSig = ""; repeats = 0; recentSigs.clear()
                                continue
                            }
                            // 3.7.152：读取已达上限后的重复 read 不算死循环；静默忽略并催促模型停止调用工具、直接汇报。
                            readBlockedRepeats++
                            android.util.Log.w(AGENT_TAG, "read-capped repeat ignored file=$readTarget repeats=$readBlockedRepeats")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, p.call))
                            val blockNote = "Error: $readTarget 本轮读取已达上限，已忽略这次重复读取。禁止再调用 read 或 browser 绕过；现在停止调用工具，用中文 1–3 句话汇报本批实际完成了什么、哪些还没做。"
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(p.call.name, ToolResult(false, blockNote, "读取已达上限，已忽略重复读取")))
                            if (readBlockedRepeats >= 2) {
                                injectNote(msgs, "已连续忽略重复读取。现在禁止调用任何工具，直接用中文 1–3 句话汇报本批实际完成了什么、哪些还没做，不要编造。")
                                return finishAfterPrompt(msgs, fixed, AgentStop.STUCK)
                            }
                            continue
                        }
                        // 3.7.188：一次成稿目标写半成品时，模型常因 content 太长把 append=true 挤掉后重复同一 write。
                        // 不再直接停机让用户手动回「继续」，而是忽略这次重复调用并明确给出 append 在前的正确格式。
                        val repeatWritePath = if (p.call.name in AgentOutput.WRITE_TOOLS)
                            Args.str(p.call.args, "path", "file", "file_path", "filename", "name", "target") else null
                        if (repeatWritePath != null && isActiveWebTarget(repeatWritePath, env) && writeLoopRescues < 2) {
                            writeLoopRescues++
                            val rf = runCatching { env.sandbox.resolve(repeatWritePath) }.getOrNull()
                            val lines = rf?.takeIf { it.isFile }?.let { fileLineCount(it) } ?: 0
                            android.util.Log.w(AGENT_TAG, "write repeat rescue #$writeLoopRescues target=$repeatWritePath lines=$lines repeats=$repeats")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, p.call))
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(p.call.name, ToolResult(
                                false,
                                "Error: 检测到你重复发送了相同的 ${p.call.name} 调用，已忽略这一次重复调用，没有写入任何内容。\n" +
                                    appendFormatNote(repeatWritePath, lines) + "\n" +
                                    "不要再重复同一个调用；现在只输出下一个带 append=true 的写入调用（append=true 放在 content 前面），只写文件末尾之后的新内容。",
                                "已忽略重复的写入调用，请 append=true 放 content 前面",
                            )))
                            lastSig = ""; repeats = 0; recentSigs.clear()
                            continue
                        }
                        // 3.7.238：持续模式（goalMode）下，重复保护不再直接让模型写「卡在哪」收尾。
                        // 先忽略这次重复调用，明确要求换一种做法继续推进（最多 4 次，真正写完文件后重置）；仍循环才真正停下。
                        if (goalMode && repeatRescues < 4) {
                            repeatRescues++
                            val target = Args.str(p.call.args, "path", "file", "file_path", "filename", "name", "target")
                                ?: Args.str(p.call.args, "url", "link", "href")
                            val targetNote = if (!target.isNullOrBlank()) "（目标：${target.take(120)}）" else ""
                            val actionHint = when (p.call.name) {
                                "read", "read_file" ->
                                    "不要再重复 read 同一文件/同一段；已经读过的内容直接用来 edit（按已知行号/old→new 做最小修改）。下一步必须只输出一个 edit 调用，不能再输出 read 调用。"
                                "browser" ->
                                    "不要反复打开/截图同一页面；先用 edit 修改目标文件或换一个不同的 action（如 read/click/type），改完再统一验证。下一步必须只输出一个 edit 调用，不能再次 browser open。"
                                "edit", "edit_file", "write", "write_file" ->
                                    "不要重复提交同一处修改；先检查上一次 edit 的真实结果和行号，改用新的 old/new 或 line 重新落盘。"
                                else ->
                                    "不要重复同一工具和相同参数；换一种明显不同的工具、参数或做法继续推进。"
                            }
                            android.util.Log.w(AGENT_TAG, "loop rescue #$repeatRescues (goalMode) tool=${p.call.name} repeats=$repeats recentSame=$recentSame cycling=$cycling calls=$calls")
                            msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, p.call))
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(p.call.name, ToolResult(
                                false,
                                "Error: 检测到重复/循环调用 ${p.call.name}${targetNote}，已忽略这一次调用，没有执行。\n" +
                                    "这是持续模式的换策略救援 #$repeatRescues/4：$actionHint\n" +
                                    "如果一直卡在引入某个外部库/后处理 addon（Bloom、EffectComposer、UnrealBloomPass、importmap/CDN 解析失败），立即放弃引入新依赖，改用页面已有能力实现简化等效效果并用 edit 落盘。\n" +
                                    "下一步只输出一个真实的 edit/write 工具调用推进，不要写「卡在哪」、不要总结、不要让用户回复继续；" +
                                    "只有全部完成并验证通过才输出最终交付和 [GOAL_DONE]。",
                                "检测到重复调用，已忽略并继续",
                            )))
                            lastSig = ""; repeats = 0; recentSigs.clear(); readBlockedRepeats = 0
                            continue
                        }
                        android.util.Log.w(AGENT_TAG, "loop detected: tool=${p.call.name} repeats=$repeats recentSame=$recentSame cycling=$cycling calls=$calls")
                        return finishAtLimit(msgs, fixed, p, AgentStop.REPEATED)
                    }
                    if (ocrDirect && ocrBlocks < 2) {
                        val availNames = tools.map { it.name }.toSet()
                        val n = ToolCallParser.canonicalizeName(p.call.name, availNames) ?: p.call.name
                        val wrong = n == "image_search" || n == "web_search" || n.contains("search", true) ||
                            n.contains("firecrawl", true) || n == "web_fetch" || n.startsWith("mcp_x_") && n.contains("scrape", true)
                        if (wrong) {
                            ocrBlocks++
                            android.util.Log.i(AGENT_TAG, "ocr-direct: blocked wrong tool ${p.call.name}, forcing direct image reading")
                            carry = AgentCarry.join(carry, ToolCallParser.visibleText(answer)).trim()
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.ocrDirectHint())
                            continue
                        }
                    }
                    var firstImageLookup = false
                    if (imageSearchPending) {
                        imageSearchPending = false
                        val availNames = tools.map { it.name }.toSet()
                        val direct = p.call.name == "image_search" || ToolCallParser.canonicalizeName(p.call.name, availNames) == "image_search"
                        if (direct) firstImageLookup = true
                        if (!direct && "image_search" in availNames) {
                            android.util.Log.i(AGENT_TAG, "image-origin: first tool ${p.call.name} blocked, forcing image_search first")
                            carry = AgentCarry.join(carry, ToolCallParser.visibleText(answer)).trim()
                            msgs += PromptMessage(PromptMessage.ASSISTANT, answer.trim().ifEmpty { "…" })
                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.imageSearchFirstHint(p.call.name))
                            continue
                        }
                    }
                    calls++
                    var call = p.call
                    // a misnamed call (ls/cat/…) is fixed to a real tool silently.
                    val avail = tools.map { it.name }.toSet()
                    // 3.7.1：旧工具名（list_dir / read_file / search_local / web_search …）换成新工具和参数
                    if (call.name !in avail) LegacyCalls.translate(call.name.trim().lowercase(), call.args)?.takeIf { it.first in avail }?.let { (n, a) ->
                        android.util.Log.i(AGENT_TAG, "legacy: ${call.name} -> $n")
                        call = call.copy(name = n, args = a)
                    }
                    if (call.name !in avail) ToolCallParser.canonicalizeName(call.name, avail)?.let { fixed0 ->
                        android.util.Log.i(AGENT_TAG, "alias: ${call.name} -> $fixed0")
                        call = call.copy(name = fixed0)
                    }
                    // a skill called like a tool (daily-news{…}) → skill(name=daily-news).
                    if (call.name !in avail && SkillTool.name in avail && env.skills?.find(call.name) != null) {
                        android.util.Log.i(AGENT_TAG, "skill as tool: ${call.name} -> skill")
                        call = call.copy(name = SkillTool.name, args = kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(call.name)) })
                    }
                    // 3.7.147：清掉模型误塞进参数里的 XML 片段（如 path="arg_function>"），避免 "列出 arg_function> 不是文件夹" 这种无效失败卡。
                    run {
                        val cleaned = ToolCallParser.cleanJunkArgs(call.args)
                        if (cleaned != call.args) {
                            android.util.Log.i(AGENT_TAG, "junk args cleaned: ${call.name} ${call.args.toString().take(160)} -> ${cleaned.toString().take(160)}")
                            call = call.copy(args = cleaned)
                        }
                    }
                    val tool = tools.firstOrNull { it.name == call.name }
                    if (tool != null && call.name in disabledTools) {
                        val note = if (call.name == "browser" && call.name in loginBlocked)
                            ToolResult(false, "Error: 浏览器停在登录/扫码页面等待用户登录，现在不要继续操作浏览器。请直接用一两句话告诉用户：当前页面需要登录，请点开「观看」（或通知里的浏览器）用手机扫码登录，登录完成后回复「继续」。", "等待用户扫码登录")
                        else ToolResult(false, "Error: 工具 ${call.name} 本轮已因失败/限流被停用，禁止再次调用。请改用其他工具（如 web、image_search）或直接回答用户。", "本轮已停用（请换工具）")
                        msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, call))
                        msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(call.name, note))
                        continue
                    }
                    // optional input files that do not exist (generate_image image="notes/x.png"
                    // invented by a small model) are dropped, so the call runs without them.
                    if (tool != null) call = call.copy(args = dropMissingInputs(tool.name, call.args, env))
                    // 3.7.174：一次成稿网页只有一个目标文件，模型 write 只发 content 漏了 path 时现场补全，
                    // 让步骤卡标题、执行参数和历史记录都是完整调用，避免一整个失败回合白算。
                    if (tool != null && (call.name in AgentOutput.WRITE_TOOLS || call.name == "edit" || call.name == "edit_file")) {
                        val filled = if (call.name in AgentOutput.WRITE_TOOLS) fillSingleShotWritePath(call.args, env.webWriteTarget)
                            else fillSingleShotEditPath(call.args, env.webWriteTarget)
                        if (filled != call.args) {
                            android.util.Log.i(AGENT_TAG, "${call.name} path auto-filled: ${Args.summary(call.args)} -> ${Args.summary(filled)}")
                            call = call.copy(args = filled)
                        }
                    }
                    // 3.7.5: MCP 工具参数修复（{arguments:{query:…}} 多包一层、query 写成 q/keyword/arg0、数组 query…）
                    if (tool is McpTool) {
                        val fixed = McpSchema.repairArgs(call.args, tool.info.schemaJson())
                        if (fixed != call.args) {
                            android.util.Log.i(AGENT_TAG, "mcp args repaired: raw=${call.args.toString().take(240)} -> ${fixed.toString().take(240)}")
                            call = call.copy(args = fixed)
                        }
                    }
                    // 3.7.8: 时效性搜索（最新/发布/价格…）自动把当前年月补进查询词，MCP 搜索同样生效
                    val freshIntent = SearchText.looksFresh(call.args.toString()) || msgs.takeLast(12).any {
                        it.role == PromptMessage.USER && !it.content.startsWith("<tool_response>") && SearchText.looksFresh(it.content)
                    }
                    val searchTool = tool != null && (call.name == WebTool.name || call.name == WebSearchTool.name || call.name.contains("search", true))
                    if (searchTool && freshIntent) {
                        val enriched = SearchText.enrichSearchArgs(call.args)
                        if (enriched != call.args) {
                            android.util.Log.i(AGENT_TAG, "fresh search query: ${Args.str(call.args, "query", "q")} -> ${Args.str(enriched, "query", "q")}")
                            call = call.copy(args = enriched)
                        }
                    }
                    // 3.7.62: 第一轮识图调用前模型常先写一句猜测答案（如“根据图片识别结果，是某某”）当 lead 显示在工具卡上方；
                    // 识图结果还没回来，这句是瞎猜——首轮 image_search 不显示 lead，等工具结果回来再回答。
                    val leadClean = BatchPlanner.stripEcho(AgentCarry.join(carry, ToolCallParser.visibleText(turn.text))).trim()
                    val leadKey = leadClean.replace(Regex("\\s+"), " ")
                    val leadNow = if (firstImageLookup || leadKey.isBlank() || leadKey == lastLeadKey) "" else {
                        lastLeadKey = leadKey
                        leadClean
                    }
                    // 3.7.169：正式写入/修改步骤沿用临时预览卡的 id，让 Compose 复用同一张卡（不会先消失再出现）。
                    val previewId = livePreview?.takeIf { live ->
                        val codeTools = AgentOutput.WRITE_TOOLS + setOf("edit", "edit_file")
                        live.tool == call.name || (live.tool in codeTools && call.name in codeTools)
                    }?.id
                    var step = AgentStep(id = previewId ?: java.util.UUID.randomUUID().toString(),
                        tool = call.name, args = Args.summary(call.args), lead = leadNow,
                        title = StepTitle.of(call.name, call.args))
                    val stepStart = System.currentTimeMillis()
                    if (tool == null && !unknownRetried) {
                        // first unknown tool — silent retry with a hint, no red card.
                        unknownRetried = true
                        android.util.Log.w(AGENT_TAG, "unknown tool \"${call.name}\" (silent retry); raw=${call.args.toString().take(200)}")
                        carry = AgentCarry.join(carry, ToolCallParser.visibleText(answer)).trim()
                        msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, call))
                        msgs += PromptMessage(PromptMessage.USER, AgentPrompt.unknownToolHint(call.name, avail))
                        continue
                    }
                    // a write the length limit cut off saves its complete lines only, then
                    // asks for the rest with append=true (it used to save the cut text and say OK).
                    var cut: AgentOutput.Cut? = null
                    var cutNothing = false
                    if (tool != null && turn.truncated && call.name in AgentOutput.WRITE_TOOLS && AgentOutput.callUnclosed(answer)) {
                        val content = Args.str(call.args, "content", "text", "data")?.let { AgentOutput.repairEscapedText(it) }
                        cut = content?.let { AgentOutput.cutWrite(it) }
                        if (cut == null) cutNothing = true
                        else {
                            val cutPath = Args.str(call.args, "path", "file", "file_path", "filename", "name", "target")
                            // 3.7.188：续写已有半成品时，append=true 若排在超长 content 后面会被输出上限截掉；
                            // 只有明确属于本次一次成稿目标且内容不是从 <!DOCTYPE/<html 整页重来时，安全地按 append 处理。
                            if (Args.bool(call.args, "append") == null && "append" !in call.args &&
                                shouldSalvageCutAsAppend(cutPath, cut.kept, env)) {
                                call = call.copy(args = kotlinx.serialization.json.JsonObject(call.args + ("append" to kotlinx.serialization.json.JsonPrimitive(true))))
                                android.util.Log.w(AGENT_TAG, "cut write to active one-shot target: restored append=true for $cutPath")
                            }
                            call = call.copy(args = kotlinx.serialization.json.JsonObject(call.args.filterKeys { it != "text" && it != "data" } +
                                ("content" to kotlinx.serialization.json.JsonPrimitive(cut.kept))))
                        }
                        android.util.Log.w(AGENT_TAG, "${call.name} cut by the length limit: kept ${cut?.lines ?: 0} line(s)")
                    }
                    codePreview(call)?.let { step = step.copy(detail = it) }
                    publish(step)
                    var result: ToolResult
                    val status: StepStatus
                    if (cutNothing) {
                        result = ToolResult(false, AgentOutput.nothingNote(Args.str(call.args, "path", "file", "file_path", "filename")),
                            I18n.s(R.string.agent245_cut_nothing))
                        status = StepStatus.ERROR
                    } else if (tool == null) {
                        // Still unknown after the retry: a gray note, not a red error card.
                        result = ToolResult(false, "Error: unknown tool \"${call.name}\". Available: ${avail.joinToString()}", "未知工具（已忽略）")
                        status = StepStatus.DENIED
                    } else if (tool is McpTool && McpSchema.missingRequired(call.args, tool.info.schemaJson()).isNotEmpty()) {
                        // 3.7.5: 必填参数丢了（模型没给 query 等）就别发坏请求给服务器，直接告诉模型正确用法让它重试
                        val missing = McpSchema.missingRequired(call.args, tool.info.schemaJson())
                        android.util.Log.w(AGENT_TAG, "mcp required args missing: tool=${tool.name} missing=$missing raw=${call.args.toString().take(240)}")
                        result = ToolResult(
                            false,
                            "Error: 调用 ${tool.name} 缺少必填参数：${missing.joinToString("、")}（模型这次没有把参数传出来）。" +
                                "正确用法：${tool.promptLine}\n请重新调用 ${tool.name}，把必填参数写成 JSON 对象，例如 {\"${missing.first()}\": \"具体内容\"}。",
                            "缺少参数 ${missing.joinToString("、")}",
                        )
                        status = StepStatus.ERROR
                    } else if (!readOnlyAudit && noProgressTarget != null && noProgressSteps >= 6 &&
                        call.name in setOf("read", "read_file", "list", "list_files", "browser")) {
                        // 3.7.217：连续 6 步只读空转后，不再继续执行 read/list/browser，直接把当前明确错误
                        // 回给模型并逼它 edit。上一版（3.7.214）模型 25 分钟只读不写，最终 0 edit 超时。
                        val issue = htmlStructureIssue(noProgressTarget) ?: lastBrowserVerificationIssue(steps, noProgressTarget)
                        editGateBlocks++
                        val msg = buildString {
                            append("Error: 已连续 $noProgressSteps 步没有修改目标文件 $noProgressTarget，暂时禁止继续调用 ${call.name}。")
                            if (!issue.isNullOrBlank()) append("\n当前明确问题：$issue。")
                            append("\n下一步必须直接调用 edit 修改 $noProgressTarget：替换/删除已知行号用 edit(path=\"$noProgressTarget\", fromLine=起始行, toLine=结束行, new=\"新代码\")（new=\"\" 表示删除，删重复段就靠这个）；只在某行前补充新代码才用 edit(path=\"$noProgressTarget\", line=行号, new=\"要插入的代码\")（line= 只插入，不会替换原行）；不允许再 read/list/browser，改完再用 browser(action=\"open\") 验证。")
                        }
                        result = ToolResult(false, msg, "必须先修改文件")
                        status = StepStatus.ERROR
                    } else {
                        val perm = tool.permissionFor(call.args, permissionOf(tool), env)
                        var decision: UserDecision? = null
                        if (perm == Permission.ASK) {
                            step = step.copy(status = StepStatus.ASKING); update(step)
                            decision = callbacks.confirm(tool, call)
                            if (decision == UserDecision.ALWAYS_ALLOW) callbacks.onAlwaysAllowCall(tool, call)
                            step = step.copy(status = StepStatus.RUNNING); update(step)
                        }
                        if (!PermissionPolicy.mayRun(perm, decision)) {
                            result = ToolResult(false, if (perm == Permission.DENY) "Error: this tool is denied in the user's settings." else "Error: the user declined this action.",
                                if (perm == Permission.DENY) "设置中已拒绝" else "用户已拒绝")
                            status = StepStatus.DENIED
                        } else {
                            callbacks.beforeTool(tool, call)
                            result = try {
                                if (tool is SuspendTool) {
                                    // long-running tool (process_file) — progress goes into its card.
                                    val running = step
                                    tool.runSuspend(call.args, env) { p -> update(running.copy(result = p)) }
                                } else runTool { tool.run(call.args, env) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                // a wrong-argument error carries the tool's full signature.
                                val usage = if (t is IllegalArgumentException) "\nUsage: ${tool.promptLine}" else ""
                                ToolResult(false, "Error: ${t.message ?: t.javaClass.simpleName}$usage", (t.message ?: "执行失败").take(40))
                            }
                            status = if (result.ok) StepStatus.OK else StepStatus.ERROR
                            if (result.ok) { failSig = ""; failRepeats = 0; failedToolCount.remove(call.name) }
                            android.util.Log.i(AGENT_TAG, "step $calls: tool=${call.name} ok=${result.ok} ${System.currentTimeMillis() - stepStart}ms")
                            if (result.ok && tool.risk in CHANGES) callbacks.onWorkspaceChanged()
                            if (result.ok && tool.risk == ToolRisk.MEMORY) callbacks.onMemoryChanged()
                        }
                    }
                    cut?.let { k ->
                        if (result.ok) {
                            val path = Args.str(call.args, "path", "file", "file_path", "filename").orEmpty()
                            val appended = Args.bool(call.args, "append") == true
                            result = result.copy(
                                output = result.output + "\n" + AgentOutput.continueNote(path, k, appended),
                                summary = I18n.s(R.string.agent245_cut_saved, k.lines),
                            )
                        }
                    }
                    // 3.7.210：每次 write/edit 成功后立刻做一次 HTML 结构检查并把未闭合括号的精确行号回给模型，
                    // 不必等到 browser open 才发现；避免模型写完/改坏后继续盲读几千行找不到位置。
                    if (result.ok && call.name in setOf("write", "write_file", "edit", "edit_file", "multi_edit")) {
                        val editedPath = Args.str(call.args, "path", "file", "file_path", "filename", "name", "target")
                        val ext = editedPath?.substringAfterLast('.', "")?.lowercase().orEmpty()
                        if (editedPath != null && ext in setOf("html", "htm", "xhtml")) {
                            val issue = htmlStructureIssue(editedPath)
                            if (!issue.isNullOrBlank()) {
                                result = result.copy(output = result.output +
                                    "\n\n【结构检查·尚未通过】$issue。若还在分步补全可继续补齐；若准备结束，必须按上面行号 edit 修复并重新 browser open 验证，出现干净页面前禁止说已修好。" +
                                    "注意：line=N 只在第 N 行前插入，绝不会替换/删除原行；不要再用 line=N 插入相同代码。删除重复声明/重复 import/重复整段请用 edit(path=\"$editedPath\", fromLine=重复行号, toLine=同段结束行号, new=\"\")，替换某几行用 fromLine/toLine + new=\"新代码\"。")
                            }
                        }
                    }
                    // 3.7.152：read 读取额度用尽的错误：记住该文件、追加明确指令，不计入连续失败/停用工具，
                    // 避免重试读取直接触发 STUCK；连续多次仍不改正再用收尾提示中止。
                    val readCapError = !result.ok && (call.name == "read" || call.name == "read_file") &&
                        (result.output.contains("已禁止继续 read") || result.summary.contains("已达上限") || result.summary.contains("已禁止继续读"))
                    // 3.7.201：read 越界（offset 超过总行数）不是工具坏了，不累计失败次数/不禁用 read，只把正确范围回给模型。
                    val readRangeError = !result.ok && (call.name == "read" || call.name == "read_file") &&
                        (result.summary.contains("读取越界") || result.output.contains("offset=") && result.output.contains("超过文件末尾"))
                    if (readCapError) {
                        Args.str(call.args, "path", "file", "file_path", "filename", "name", "target")?.let { readCapFiles += fileKey(it) }
                        readCapHits++
                        result = result.copy(output = result.output +
                            "\n【系统提示】该文件本轮读取额度已用完，不要再调用 read，也不要用 browser/page_source 绕过；" +
                            "请立刻用 edit(path=原文件名, old=\"已读原文\", new=\"新代码\") 或 edit(path=原文件名, fromLine=起始行, toLine=结束行, new=\"新代码\") 修改（line=N 只在第 N 行前插入，不会替换原行），或停止调用工具用 1–3 句话汇报本批实际完成与未完成。")
                        android.util.Log.w(AGENT_TAG, "read cap hit: file=${readCapFiles.lastOrNull()} hits=$readCapHits")
                    }
                    if (readCapError && readCapHits >= 4) {
                        update(step.copy(result = result.summary, status = status, detail = result.output))
                        msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, call))
                        msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(call.name, result))
                        injectNote(msgs, "该文件读取已多次被拒绝。禁止再调用任何工具，直接用中文 1–3 句话汇报本批实际完成了什么、哪些还没做，不要编造。")
                        return finishAfterPrompt(msgs, fixed, AgentStop.STUCK)
                    }
                    var editStuck = false
                    var editStuckCount = 0
                    if (!result.ok && tool != null && !readCapError && !readRangeError) {
                        val missingWritePath = (call.name == "write" || call.name == "write_file") &&
                            result.summary == "缺少参数 path"
                        // 3.7.188：一次成稿目标上因 append 被截断/漏写而触发整页覆盖守卫时，先给一次带
                        // append 在前格式的纠偏，不急着累计相同失败把 write 停用或 STUCK 停机。
                        val writeGuardPath = if (call.name in AgentOutput.WRITE_TOOLS)
                            Args.str(call.args, "path", "file", "file_path", "filename", "name", "target") else null
                        val writeAppendGuardError = writeGuardPath != null && isActiveWebTarget(writeGuardPath, env) &&
                            (result.output.contains("append=true") || result.summary.contains("续写本次目标") || result.summary.contains("拒绝整页覆盖"))
                        if (writeAppendGuardError && writeLoopRescues < 2) {
                            writeLoopRescues++
                            val gf = runCatching { env.sandbox.resolve(writeGuardPath!!) }.getOrNull()
                            val glines = gf?.takeIf { it.isFile }?.let { fileLineCount(it) } ?: 0
                            android.util.Log.w(AGENT_TAG, "write append guard rescue #$writeLoopRescues target=$writeGuardPath lines=$glines")
                            failSig = ""; failRepeats = 0
                            lastSig = ""; repeats = 0; recentSigs.clear()
                            result = result.copy(output = result.output + "\n\n【系统提示】" + appendFormatNote(writeGuardPath, glines))
                        } else {
                        val n = (failedToolCount[call.name] ?: 0) + 1
                        failedToolCount[call.name] = n
                        val fSig = call.name + "|" + result.summary.take(80)
                        failRepeats = if (fSig == failSig) failRepeats + 1 else 1
                        failSig = fSig
                        val err = result.output
                        // 3.7.52: 以前用 err.contains("429") 判断限流，结果页面上的「4294 点赞」也会命中 429，
                        // 第一次「找不到元素」就被当硬失败立刻停用 browser。现在只认真正的 HTTP 状态码/限流文案。
                        val hardFail = HARD_FAIL_WORDS.any { err.contains(it, true) } || HARD_HTTP_CODE.containsMatchIn(err.take(400))
                        // 3.7.49/3.7.52: browser 的「找不到元素/点空了/页面还没加载好」是可恢复的软失败——页面动态变化、
                        // 需要先 read 拿新编号或换截图坐标；不要几次没点中就停用，让它多找几遍（只有限流/参数等硬失败立即停用）。
                        val browserSoft = call.name == "browser" && !hardFail
                        // 3.7.121/3.7.203: edit 参数/原文匹配失败是可恢复问题，不永久停用 edit；连续 5 次失败本轮诚实暂停。
                        val editSoft = call.name == "edit"
                        // 3.7.153：write 缺 content/参数写错也是可恢复问题，不能两次就永久停用并让模型告诉用户
                        // 「write 工具不可用，请手动创建文件」。多给几次并明确引导改用 edit 修改已有文件。
                        val writeSoft = (call.name == "write" || call.name == "write_file") && !hardFail
                        val limit = when { browserSoft -> 30; editSoft -> 5; writeSoft -> 4; else -> 2 }
                        if (editSoft) {
                            // 3.7.203：edit 参数/原文匹配失败不再永久加入 disabledTools——
                            // 长任务里其余工具会继续跑很久，永久停用 edit 会让模型只剩 read 空转。
                            // 成功一次就清零计数；连续 5 次没成功则本轮直接如实暂停，等用户回复「继续」重试。
                            if (n >= limit) {
                                editStuck = true
                                editStuckCount = n
                                result = result.copy(output = result.output +
                                    "\n（提示：edit 已连续失败 $n 次，本轮先暂停并如实告知用户任务未完成；回复「继续」会重新启用 edit 重试，不要改用 write 整页覆盖已有文件。）")
                                android.util.Log.w(AGENT_TAG, "edit paused after $n soft failures")
                            } else {
                                result = result.copy(output = result.output + "\n（提示：这是 edit 的参数或原文匹配问题，不是文件不能用；按上面的正确写法修正参数后继续用 edit 只改报错的那几行，不要改用 write 整页覆盖已有 HTML/JS/CSS 文件。）")
                            }
                        } else if (hardFail || n >= limit) {
                            disabledTools += call.name
                            val note = when {
                                call.name == "browser" ->
                                    "\n\n【系统提示】工具 browser 本轮已失败 $n 次，已停用（可能是页面没加载好、或元素不在当前画面）。请如实告诉用户哪一步没成功、卡在哪里；严禁编造「已完成 / 已点赞 / 已评论 / 模拟操作结果」。"
                                writeSoft ->
                                    "\n\n【系统提示】工具 ${call.name} 本轮因连续参数失败已临时停用；这只是本轮的临时限制，不是 App 没有写入/创建文件的能力，也不代表工作区文件不存在。工作区已有文件时请改用 edit(path=原文件名, old=…, new=…) 或 edit(path=原文件名, fromLine=起始行, toLine=结束行, new=新代码) 修改（line=N 只在第 N 行前插入，不替换原行）；绝不能要求用户手动创建或修改文件。"
                                else ->
                                    "\n\n【系统提示】工具 ${call.name} 本轮已失败/不可用（第 $n 次），现已临时停用；不要再次调用它，请改用其他可用工具或直接回答。"
                            }
                            result = result.copy(output = result.output + note)
                            android.util.Log.w(AGENT_TAG, "tool disabled for this run: ${call.name} (fail #$n, hard=$hardFail)")
                        } else if (browserSoft) {
                            result = result.copy(output = result.output + "\n（提示：这次只是没成功，不算失败，可以继续多试几次：先 browser(action=read) 看最新元素编号，或看截图用 x,y 坐标点击；页面加载慢就稍等再试。没成功前不要对用户说已完成。若截图/页面显示需要登录，才告诉用户扫码登录。）")
                        } else if (writeSoft) {
                            // 3.7.174：缺 path 的 write 已尽量自动补全；确实补不了时只回一句短指令，
                            // 不再追加一屏 Usage/提示占满上下文，避免模型为同一处格式问题反复思考。
                            result = result.copy(output = result.output + if (missingWritePath)
                                "\n（提示：下一次 write 必须把目标文件名写进 path 参数，例如 path=\"index.html\"，不要省略 path 或只发 content。）"
                            else
                                "\n（提示：这次 write 失败只是参数/写法问题，不是 App 没有写入能力，也不代表文件不存在。要修改已有 HTML/JS/CSS 请改用 edit(path=原文件名, old=…, new=…) 或 edit(path=原文件名, fromLine=起始行, toLine=结束行, new=新代码)，只在某行前补代码才用 edit(path=原文件名, line=行号, new=要插入的代码)（line 只插入不替换）；不要把临时失败说成 write 不可用，更不要要求用户手动创建或修改文件。）")
                        }
                        }
                    }
                    // 3.7.52: 明确的登录/扫码页面——本次运行不再让模型碰浏览器，迫使它停下请用户扫码。
                    if (call.name == "browser" && result.output.contains(BrowserText.LOGIN_MARK)) {
                        disabledTools += "browser"
                        loginBlocked += "browser"
                        android.util.Log.i(AGENT_TAG, "browser paused: login page, asking user to scan")
                    }
                    update(step.copy(result = result.summary, status = status,
                        detail = (if (result.ok) codePreview(call) else null) ?: result.output, plan = result.plan, images = result.images, videos = result.videos))
                    if (editStuck) {
                        val lastErr = result.summary.ifBlank { result.output.lineSequence().firstOrNull().orEmpty().take(120) }
                        val text = "⚠️ 任务尚未完成：edit 连续失败 $editStuckCount 次，本轮已暂停。\n" +
                            "最近一次错误：$lastErr\n" +
                            "文件当前内容以磁盘为准；请检查失败原因后回复「继续」重新尝试（可先用 read 查看准确行号，再用 edit(path, fromLine, toLine, new) 或 edit(path, line, new) 修改）。"
                        return AgentOutcome(text, steps.toList(), AgentStop.STUCK, "edit 连续失败 $editStuckCount 次，任务未完成，已暂停",
                            transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, text))
                    }
                    if (editGateBlocks >= 3) {
                        injectNote(msgs, "【进度保护】连续 3 次只读/浏览器调用被拦截后仍未调用 edit 修改 $noProgressTarget，停止空转，如实汇报。")
                        return finishAfterPrompt(msgs, fixed, AgentStop.STUCK)
                    }
                    // the model's own text (cut at the end of its call), not a rewritten
                    // canonical block: it matches what the engine decoded, so the KV cache is kept.
                    msgs += PromptMessage(PromptMessage.ASSISTANT, rawCall(answer, call))
                    val shown = if (searchTool && freshIntent && result.ok) result.copy(output = result.output + "\n" + AgentPrompt.freshSearchNote()) else result
                    // 3.7.1 read 图片 + 3.7.48 浏览器截图：图跟着这条工具结果给能看图的模型。
                    // 同时清掉历史里的旧图：本地 mtmd 只吃最后一条带图消息，旧截图留着只会占上下文、误导模型看旧画面。
                    val vis = result.seeImages + shown.visionImages
                    if (vis.isNotEmpty()) {
                        for (k in 0 until msgs.size) if (msgs[k].images.isNotEmpty()) msgs[k] = msgs[k].copy(images = emptyList())
                    }
                    msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse(call.name, shown), images = vis)
                    // 3.7.239：真正落盘修改说明有进展，重新给持续模式的循环/卡住恢复额度。
                    if (result.ok && call.name in MUTATING_TOOLS) {
                        repeatRescues = 0
                        goalStuckRescues = 0
                    }
                    // 3.7.193：网页任务卡在「只读/只截图但一直不改文件」的保护。
                    // 2026-12-30 的雨夜便利店任务 5.5 小时 81 步没有任何 write/edit，模型反复整文件重读、
                    // 重开浏览器截图，原有重复调用检测只认完全相同的参数，拦不住变化 offset/动作的空转。
                    if (!readOnlyAudit && noProgressTarget != null) {
                        val mutated = result.ok && call.name in MUTATING_TOOLS
                        if (mutated) {
                            noProgressSteps = 0
                            noProgressNudges = 0
                        } else {
                            noProgressSteps++
                            val browserSeen = hasBrowserVerification(steps)
                            val unfinished = targetUnfinishedIssue(noProgressTarget)
                                ?: lastBrowserVerificationIssue(steps, noProgressTarget)
                            val goalMissing = if (goalMode) missingGoalDeliverables(deliverableStartedAt, deliverableBaseline) else emptyList()
                            if (noProgressSteps == 6 && noProgressNudges == 0) {
                                noProgressNudges++
                                android.util.Log.w(AGENT_TAG, "no-progress nudge #1 target=$noProgressTarget steps=$noProgressSteps")
                                val state = buildString {
                                    if (unfinished != null) append("目标文件仍未完成：$unfinished。")
                                    if (goalMissing.isNotEmpty()) append("还缺交付文件：${goalMissing.joinToString("、")}。")
                                    if (!browserSeen) append("本轮还没有用 browser 打开核实过页面。")
                                }
                                injectNote(msgs, "【进度保护】已经连续 $noProgressSteps 步没有修改目标文件 $noProgressTarget。$state 不要重复整文件 read/list；下一步必须立刻用 edit 按上面的行号修复（缺文件才用 write），未修改前 read/list/browser 都会被拦下；改完立刻调用 browser(action=\"open\", url=\"$noProgressTarget\") 看真实截图/报错。禁止继续只读空转，禁止编造验证通过。")
                            } else if (noProgressSteps >= 12) {
                                // 3.7.200：/goal 还缺交付物、或目标 HTML 仍有占位符/从未打开验证时，不直接硬停；
                                // 先给 2 次明确救援，要求 edit/write 落盘并 browser 打开核实。
                                if (noProgressRescues < 2 && (goalMissing.isNotEmpty() || unfinished != null)) {
                                    noProgressRescues++
                                    noProgressSteps = 0
                                    noProgressNudges = 0
                                    android.util.Log.w(AGENT_TAG, "no-progress rescue #$noProgressRescues target=$noProgressTarget missing=$goalMissing unfinished=$unfinished")
                                    val state = buildString {
                                        if (unfinished != null) append("目标文件 $noProgressTarget 仍有未完成占位符：$unfinished。")
                                        if (goalMissing.isNotEmpty()) append("还缺用户明确要求的交付文件：${goalMissing.joinToString("、")}。")
                                        if (!browserSeen) append("本轮还没有用 browser 打开核实过。")
                                    }
                                    injectNote(msgs, "【进度保护·救援】已连续 12 步只读没有修改任何文件，不能这样结束任务。$state 下一步禁止再整文件 read/list，必须立刻：先用 edit 替换占位符/补写功能或用 write 创建缺失文件；改完立刻调用 browser(action=\"open\", url=\"$noProgressTarget\") 打开核实，确认无脚本错误、画面真实可见后才能收尾。")
                                } else {
                                    android.util.Log.w(AGENT_TAG, "no-progress stop target=$noProgressTarget steps=$noProgressSteps")
                                    // 如果整轮一次 browser 都没成功调用过，App 在收尾前自动做一次真实打开验证，
                                    // 避免像 3.7.199 那样模型从没打开页面却直接写“没验证”结束。
                                    var autoVerified = false
                                    if (!browserSeen && noProgressTarget != null) {
                                        val bt = tools.firstOrNull { it.name == "browser" }
                                        if (bt != null) {
                                            val autoArgs = kotlinx.serialization.json.buildJsonObject {
                                                put("action", kotlinx.serialization.json.JsonPrimitive("open"))
                                                put("url", kotlinx.serialization.json.JsonPrimitive(noProgressTarget))
                                            }
                                            val autoResult = try { runTool { bt.run(autoArgs, env) } } catch (t: Throwable) {
                                                if (t is CancellationException) throw t
                                                ToolResult(false, "Error: 自动打开验证失败：${t.message ?: t.javaClass.simpleName}", "自动验证失败")
                                            }
                                            val autoStep = AgentStep(tool = "browser", title = "打开网页（自动验证）",
                                                args = "action=open, url=$noProgressTarget", result = autoResult.summary,
                                                status = if (autoResult.ok) StepStatus.OK else StepStatus.ERROR,
                                                detail = autoResult.output)
                                            steps += autoStep
                                            callbacks.onSteps(steps.toList())
                                            msgs += PromptMessage(PromptMessage.ASSISTANT, "browser(action=\"open\", url=\"$noProgressTarget\")")
                                            msgs += PromptMessage(PromptMessage.USER, AgentPrompt.toolResponse("browser", autoResult))
                                            autoVerified = true
                                            android.util.Log.i(AGENT_TAG, "no-progress auto browser verify ok=${autoResult.ok} target=$noProgressTarget")
                                        }
                                    }
                                    injectNote(msgs, "【进度保护】已连续 $noProgressSteps 步没有修改任何工作区文件，判断为无进展循环，现已停止本次工具调用。${if (autoVerified) "App 已在停止前自动执行一次 browser 打开验证，结果见上一条 tool_response。" else ""}禁止再调用任何工具，用中文 1–3 句话如实汇报：目标文件是否存在、最近一次浏览器真实结果是什么（是否真的打开、有无脚本错误）、还有哪些没完成/没验证；不要把空页、黑屏或截图失败说成验证通过。")
                                    return finishAfterPrompt(msgs, fixed, AgentStop.STUCK)
                                }
                            }
                        }
                    }
                    val failLimit = if (call.name == "browser") 6 else 3
                    if (!result.ok && !readCapError && failRepeats >= failLimit) {
                        android.util.Log.w(AGENT_TAG, "unrecoverable repeated failure: tool=${call.name} repeats=$failRepeats summary=${result.summary}")
                        injectNote(msgs, AgentPrompt.stuckNote(call.name, result.summary.ifBlank { "连续失败 $failRepeats 次" }))
                        return finishAfterPrompt(msgs, fixed, AgentStop.STUCK)
                    }
                }
            }
        }
    }

    /** appends [note] to the newest user-side message (a tool result or the request), or adds one. */
    private fun injectNote(msgs: MutableList<PromptMessage>, note: String) {
        val i = msgs.lastIndex
        if (i >= 0 && msgs[i].role == PromptMessage.USER) msgs[i] = msgs[i].copy(content = msgs[i].content.trimEnd() + "\n\n" + note.trim())
        else msgs += PromptMessage(PromptMessage.USER, note.trim())
        android.util.Log.i(AGENT_TAG, "user note injected (${note.length} chars)")
    }

    /** 3.7.198：收尾时整理目标 HTML 和本次任务新写入/修改的其他 HTML（如作品名成品副本）；有改写返回 true。 */
    private fun autoFixStandaloneHtmlOutputs(mainTarget: String, since: Long): Boolean {
        var changed = autoFixStandaloneHtml(mainTarget)
        val root = env.sandbox.root
        val mainFile = runCatching { java.io.File(root, mainTarget.trimStart('/')).canonicalFile }.getOrNull()
        runCatching {
            root.walkTopDown().maxDepth(2).forEach { f ->
                if (!f.isFile || f.length() <= 0L || f.lastModified() < since - 1000L) return@forEach
                val ext = f.name.substringAfterLast('.', "").lowercase()
                if (ext !in setOf("html", "htm", "xhtml")) return@forEach
                val canon = runCatching { f.canonicalFile }.getOrNull() ?: return@forEach
                if (canon == mainFile) return@forEach
                if (autoFixStandaloneHtml(env.sandbox.relative(f))) changed = true
            }
        }
        return changed
    }

    /** 3.7.198：收尾时把目标 HTML 原文件自动整理成外部浏览器可直接打开的独立 HTML；有改写返回 true。 */
    private fun autoFixStandaloneHtml(target: String): Boolean {
        val ext = target.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("html", "htm", "xhtml")) return false
        val f = java.io.File(env.sandbox.root, target.trimStart('/'))
        if (!f.isFile || !f.canWrite()) return false
        val html = runCatching { f.readText() }.getOrNull() ?: return false
        val fixed = com.iris.localai.ui.markdown.ThreeAssets.standalone(html) ?: return false
        return runCatching {
            env.undo.snapshot(env.sandbox, f, "外部浏览器兼容整理", env.clock())
            f.writeText(fixed, Charsets.UTF_8)
            env.reads.remove(env.sandbox.relative(f))
            env.readRanges.remove(env.sandbox.relative(f))
            env.readStamps.remove(env.sandbox.relative(f))
            true
        }.getOrDefault(false)
    }

    /** 3.7.195：读取目标 HTML 原文件并检查末尾 importmap / TEST 调试脚本等结构问题。 */
    private fun htmlStructureIssue(target: String): String? {
        val ext = target.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("html", "htm", "xhtml")) return null
        val f = runCatching { env.sandbox.resolve(target) }.getOrNull()?.takeIf { it.isFile }
            ?: java.io.File(env.sandbox.root, target.trimStart('/')).takeIf { it.isFile }
            ?: java.io.File(env.sandbox.root, target.substringAfterLast('/')).takeIf { it.isFile }
            ?: return null
        val html = runCatching { f.readText() }.getOrNull() ?: return null
        return com.iris.localai.ui.markdown.ThreeAssets.structureIssue(html)
    }

    /** 3.7.200：步卡里的 browser 参数摘要形如 `action=open, url=index.html`（JSON 形式也兼容）。 */
    private val browserActionRe = Regex("(?:[\"']action[\"']\\s*[:=]\\s*[\"']?|\\baction\\s*[:=]\\s*[\"']?)(open|read|snapshot|look|next|shot)\\b", RegexOption.IGNORE_CASE)

    /** 3.7.205：目标文件最近一次成功写入/修改的步骤下标；没有修改过返回 -1。 */
    private fun lastTargetMutationIndex(steps: List<AgentStep>, target: String): Int {
        val base = target.substringAfterLast('/')
        return steps.indexOfLast { st ->
            st.status == StepStatus.OK &&
                st.tool in setOf("write", "write_file", "edit", "edit_file", "multi_edit") &&
                (st.args.contains(target) || st.args.contains(base))
        }
    }

    /**
     * 3.7.205：本轮是否在【最后一次修改目标文件之后】成功用 browser 打开/读取/截图过目标页面。
     * 旧实现只要本轮任何时间成功打开过一次就放行，写坏文件后不复验也会被当作“验证通过”交付。
     */
    private fun hasBrowserVerification(steps: List<AgentStep>, target: String? = null): Boolean {
        if (target == null) {
            return steps.any { it.tool == "browser" && it.status == StepStatus.OK && browserActionRe.containsMatchIn(it.args) }
        }
        val lastMut = lastTargetMutationIndex(steps, target)
        val base = target.substringAfterLast('/')
        return steps.withIndex().any { (i, st) ->
            i > lastMut && st.tool == "browser" && st.status == StepStatus.OK &&
                browserActionRe.containsMatchIn(st.args) &&
                (st.args.contains(target) || st.args.contains(base))
        }
    }

    /** 3.7.200：目标 HTML 是否还留着模型没写完的占位符（如 `//__FILL_INTERIOR__`）。 */
    private fun targetUnfinishedIssue(target: String): String? {
        val ext = target.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("html", "htm", "xhtml")) return null
        val f = java.io.File(env.sandbox.root, target.trimStart('/'))
        if (!f.isFile) return null
        val html = runCatching { f.readText() }.getOrNull() ?: return null
        val marks = Regex("//\\s*__FILL_[A-Za-z0-9_]*__|__FILL_[A-Za-z0-9_]*__")
            .findAll(html).map { it.value.trim() }.distinct().take(5).toList()
        val structural = runCatching { com.iris.localai.ui.markdown.ThreeAssets.structureIssue(html) }.getOrNull()
        if (structural.isNullOrBlank()) return marks.takeIf { it.isNotEmpty() }?.joinToString("、")
        return (marks.joinToString("、") + "；" + structural).trim('；')

    }

    /** 3.7.194：取最近一次 browser 工具结果里仍然存在的页面脚本错误；没有则返回 null。 */
    private fun lastBrowserVerificationIssue(steps: List<AgentStep>, target: String? = null): String? {
        // 3.7.205：只检查目标文件最后一次修改之后的 browser 结果；更早版本的报错已经被新版本覆盖。
        val lastMut = if (target != null) lastTargetMutationIndex(steps, target) else -1
        val base = target?.substringAfterLast('/')
        val browsers = steps.drop(lastMut.coerceAtLeast(-1) + 1).filter {
            it.tool == "browser" && (target == null || it.args.contains(target) || it.args.contains(base ?: ""))
        }
        val actionRe = Regex("(?:[\"']action[\"']\\s*[:=]\\s*[\"']?|\\baction\\s*[:=]\\s*[\"']?)(open|read|snapshot|look|next)\\b", RegexOption.IGNORE_CASE)
        val b = browsers.lastOrNull { actionRe.containsMatchIn(it.args) } ?: browsers.lastOrNull() ?: return null
        val text = (b.detail ?: "").ifBlank { b.result ?: "" }
        val marks = listOf("页面脚本错误", "[脚本错误]", "Failed to resolve module specifier", "网页无法打开")
        val line = text.lineSequence().firstOrNull { l -> marks.any { l.contains(it, true) } } ?: return null
        val trimmed = line.trim()
        return (if (trimmed.length > 260) trimmed.take(260) else trimmed).ifBlank { marks.first() }
    }

    /** optional reference-file args per tool (inputs only — never output paths). */
    private val OPTIONAL_INPUTS = mapOf(
        GenerateImageTool.name to listOf("image", "init_image", "image_path", "path"),
        "generate_video" to listOf("image", "first_frame", "init_image", "image_path", "path"),
    )

    private fun dropMissingInputs(tool: String, args: kotlinx.serialization.json.JsonObject, env: ToolEnv): kotlinx.serialization.json.JsonObject {
        val keys = OPTIONAL_INPUTS[tool] ?: return args
        val drop = keys.filter { k ->
            val v = Args.primitive(args, k)?.trim() ?: return@filter false
            v.isEmpty() || runCatching { !env.sandbox.resolve(v).isFile }.getOrDefault(true)
        }
        if (drop.isEmpty()) return args
        android.util.Log.i(AGENT_TAG, "$tool: dropped missing optional input(s) $drop")
        return kotlinx.serialization.json.JsonObject(args.filterKeys { it !in drop })
    }

    /** Step limit / loop hit: one last turn without tools for a summary (a stray call in it is dropped). */
    private suspend fun finishAtLimit(msgs: MutableList<PromptMessage>, fixed: Int, p: ParsedReply.Call, stop: AgentStop = AgentStop.MAX_STEPS): AgentOutcome {
        msgs += PromptMessage(PromptMessage.ASSISTANT, p.call.canonical())
        val note = if (stop == AgentStop.REPEATED) AgentPrompt.repeatStopNote() else AgentPrompt.STEP_LIMIT
        msgs += PromptMessage(PromptMessage.USER, note)
        return finishAfterPrompt(msgs, fixed, stop)
    }

    /** Final summary turn after a stop note has already been appended to [msgs]. */
    private suspend fun finishAfterPrompt(msgs: MutableList<PromptMessage>, fixed: Int, stop: AgentStop): AgentOutcome {
        fit(msgs, fixed)
        val turn = model.complete(msgs.toList()) { callbacks.onText(AgentCarry.join(carry, ToolCallParser.visibleText(it))) }
        val r = ToolCallParser.parse(answerOf(turn.text))
        var text = when (r) {
            is ParsedReply.Final -> turn.text
            is ParsedReply.Call -> r.before
            is ParsedReply.Malformed -> r.before
        }
        // nothing said at the limit → the newest tool results instead of an empty bubble.
        val said = if (r is ParsedReply.Final) r.text else text
        if (turn.error == null && said.isBlank()) text = closeThink(turn.text.takeIf { r is ParsedReply.Final }.orEmpty()) + fallbackAnswer(steps)
        if (carry.isNotBlank()) { text = AgentCarry.join(carry, text); carry = "" }
        // 3.7.210：STUCK 收尾同样要如实标注。上一版最后一轮 0 次 edit 却在正文里说「本轮实际修掉了四处问题」，
        // 且最终回复没有带 ⚠️ 未修复警告；这里统一补上真实状态（未修改 / 目标 HTML 仍有结构问题及精确行号）。
        if (stop == AgentStop.STUCK) {
            val editTools = setOf("write", "write_file", "edit", "edit_file", "multi_edit")
            val didEdit = steps.any { it.status == StepStatus.OK && it.tool in editTools }
            val htmlTargetRe = Regex("""(?:path|file|file_path|filename|name|target)=([^\s,，]+\.(?:html?|xhtml))""", RegexOption.IGNORE_CASE)
            val editedTarget = steps.asReversed().firstOrNull { it.status == StepStatus.OK && it.tool in editTools && htmlTargetRe.containsMatchIn(it.args) }
                ?.let { htmlTargetRe.find(it.args)?.groupValues?.get(1)?.trim('"', '\'') }
            val target = editedTarget ?: steps.asReversed().firstNotNullOfOrNull { st ->
                htmlTargetRe.find(st.args)?.groupValues?.get(1)?.trim('"', '\'')
            }
            val issue = target?.let { htmlStructureIssue(it) }
            val browserIssue = target?.let { lastBrowserVerificationIssue(steps, it) }
            val prefix = buildString {
                if (!didEdit) append("⚠️ 本轮没有对任何文件做出成功修改。")
                if (!issue.isNullOrBlank()) {
                    if (isNotEmpty()) append("\n")
                    append("⚠️ 目标 HTML 仍未通过结构检查：").append(issue)
                }
                if (!browserIssue.isNullOrBlank()) {
                    if (isNotEmpty()) append("\n")
                    append("⚠️ 最近一次浏览器验证仍失败：").append(browserIssue)
                }
            }
            if (prefix.isNotBlank() && !text.startsWith("⚠️")) text = prefix + "\n\n" + text
        }
        return AgentOutcome(text, steps.toList(), stop, turn.error,
            transcript = msgs + PromptMessage(PromptMessage.ASSISTANT, answerOf(text).trim()))
    }

    /**
     * [note] added to the newest user message (a tool response or the request) rather than as
     * a new message, so roles still alternate (Gemma-style templates reject two user turns).
     */
    /** 3.7.239：持续模式里把「卡在哪 / 反复用某工具 / 重复调用」当成最终回答的残句识别出来。 */
    private fun looksLikeStuckFinal(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val heads = listOf("卡在哪", "卡住了", "无法继续", "我反复用", "反复用 `", "连续用了太多次", "检测到重复调用", "同一工具/参数重复", "死循环")
        if (heads.any { t.contains(it) }) return true
        return t.length <= 220 && t.contains("反复") && (t.contains("工具") || t.contains("调用") || t.contains("read") || t.contains("browser"))
    }

    /** 3.7.239：被输出上限截断在半句（未闭合的反引号/代码围栏/冒号结尾）也当成未完成回答。 */
    private fun looksIncompleteFinal(text: String, truncated: Boolean): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val backticks = t.count { it == '`' }
        if (backticks % 2 == 1) return true
        if (t.count { it == '`' } >= 3 && t.count { it == '`' } % 2 == 1) return true
        if (truncated && (t.endsWith("：") || t.endsWith("，") || t.endsWith("、") || t.endsWith("用") || t.endsWith("是"))) return true
        return false
    }

    /** 3.7.128：模型把「无法生成工具调用 / 原因：api」当成最终回答，而不是真的发出一次工具调用。 */
    private fun looksLikeToolUnavailable(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 500) return false
        if (t.contains("```tool") || t.contains("<tool_call>") || t.contains("<|tool_call>")) return false
        if (Regex("(?i)(模型)?无法生成长?工具调用|无法(生成|发起|发出|调用).{0,8}工具调用|工具调用.{0,8}(失败|异常|错误|不可用)").containsMatchIn(t)) return true
        return t.contains("工具调用") && Regex("(?i)原因\\s*[:：]\\s*(api|接口)").containsMatchIn(t)
    }

    /** 「只承诺不调用」：正文里出现调用意向词。 */
    private fun looksLikePromise(text: String): Boolean {
        if (text.contains("```tool") || text.contains("<tool_call>") || text.contains("<|tool_call>")) return false
        val t = text.trim()
        if (t.length > 400) return false
        val intent = Regex("(我将|我来|正在|准备|即将|稍等|请稍等|稍候|马上|立刻|这就|开始|尝试|重新执行|再次尝试|已准备好).{0,12}(使用|调用|搜索|搜图|识图|执行|进行|查找|查询|检索|尝试|定位|点击|输入|打开|滚动|操作|提交|填写|发布|评论|点赞|查看|继续)")
        return intent.containsMatchIn(t) || Regex("(正在|请稍等|稍候|接下来).{0,10}(搜索|处理|查询|调用|定位|点击|输入|打开|操作|查看|总结|评论|点赞|继续)").containsMatchIn(t)
    }

    /** 做过工具步骤后，只有很短、明显是「马上继续做」的句子才算空承诺；带完整结果的正常回答不拦。 */
    private fun looksLikeStopPromise(text: String): Boolean {
        if (text.contains("```tool") || text.contains("<tool_call>") || text.contains("<|tool_call>")) return false
        val t = text.trim()
        if (t.length > 200) return false
        return looksLikePromise(t)
    }

    /** 从承诺文本里挑出它说要用、且真实存在的工具名（如 image_search / mcp_x_firecrawl_search）。 */
    private fun promisedTool(text: String, available: List<String>): String? {
        val names = available.filter { it.length > 3 && it != "calculator" }
        val direct = names.filter { text.contains(it) }.maxByOrNull { it.length }
        if (direct != null) return direct
        if (!looksLikePromise(text)) return null
        if (Regex("(搜图|识图|反向|图片搜索|以图搜图)").containsMatchIn(text)) {
            return available.firstOrNull { it == ImageSearchTool.name }
                ?: names.firstOrNull { it.contains("image") || it.contains("lens") }
        }
        if (Regex("(搜索|联网|查询|检索|查一下|搜一下)").containsMatchIn(text)) {
            return names.firstOrNull { it.contains("search") || it.contains("web") }
        }
        return null
    }

    private fun nudge(msgs: MutableList<PromptMessage>, note: String) {
        val i = msgs.indexOfLast { it.role == PromptMessage.USER }
        if (i == msgs.lastIndex && i >= 0) msgs[i] = msgs[i].copy(content = msgs[i].content.trimEnd() + "\n" + note)
        else msgs += PromptMessage(PromptMessage.USER, note)
    }

    /** The model's reply as written (already cut after its call); the canonical block if it is empty. */
    private fun rawCall(answer: String, call: ToolCall): String = answer.trim().ifEmpty { call.canonical() }

    /** the raw output of an unreadable call attempt, in logcat-sized pieces. */
    private fun logRaw(attempt: Int, error: String, raw: String) {
        android.util.Log.w(AGENT_TAG, "unreadable call attempt $attempt ($error), raw ${raw.length} chars:")
        raw.chunked(3000).forEachIndexed { i, c -> android.util.Log.w(AGENT_TAG, "raw[$attempt.$i] $c") }
    }

    private fun publish(s: AgentStep) {
        carry = ""
        livePreviewId = null
        steps += s; callbacks.onSteps(steps.toList())
        // the turn's text now lives on the step (above its card); the live text starts over.
        callbacks.onText("")
    }

    private fun update(s: AgentStep) {
        val i = steps.indexOfFirst { it.id == s.id }
        if (i >= 0) steps[i] = s else steps += s
        callbacks.onSteps(steps.toList())
    }

    /**
     * Keeps the prompt under [contextBudget]. 1.13.0 order (the old one dropped whole earlier turns
     * while their big tool outputs survived, so the model "forgot" what was just asked):
     *  1. tool outputs of earlier turns are shortened to their head ([EARLIER_KEEP] chars);
     *  2. the oldest tool outputs of this run are replaced by a stub;
     *  3. tool outputs of earlier turns are replaced by a stub;
     *  4. the oldest earlier rounds are dropped whole (a round = a user request and everything up to
     *     the next one), so the history never starts with an assistant turn or a tool response.
     * System prompt and the current request always stay.
     */
    private fun fit(msgs: MutableList<PromptMessage>, fixedIn: Int): Int {
        var fixed = fixedIn
        fun total() = msgs.sumOf { TokenEstimator.message(it.content) + it.images.size * IMAGE_TOKENS }
        if (total() <= contextBudget) return fixed
        val start = if (msgs.firstOrNull()?.role == PromptMessage.SYSTEM) 1 else 0
        val before = msgs.size
        fun isToolOut(m: PromptMessage) = m.role == PromptMessage.USER && m.content.startsWith("<tool_response>") && m.content != AgentPrompt.ELIDED
        // 1. shorten earlier turns' tool outputs
        for (i in start until (fixed - 1).coerceAtLeast(start)) {
            if (total() <= contextBudget) return fixed
            val m = msgs[i]
            if (isToolOut(m)) msgs[i] = m.copy(content = shortenToolOutput(m.content, EARLIER_KEEP), images = emptyList())
        }
        // 2. this run's oldest outputs (2.1.7: never the newest one — the answer turn after a step
        // limit or an empty reply ends on a note, so "all but the last message" could stub it out)
        // 3.7.193：先把本轮旧工具输出缩成开头 CURRENT_KEEP 字符，而不是直接换成完全空白的 ELIDED。
        // 小模型看到「earlier tool output removed」会以为自己没读过文件，从而整文件重新 read 死循环。
        val newest = msgs.indexOfLast { isToolOut(it) }
        for (i in fixed until msgs.size - 1) {
            if (total() <= contextBudget) return fixed
            if (i == newest) continue
            val m = msgs[i]
            if (isToolOut(m)) msgs[i] = m.copy(content = shortenToolOutput(m.content, CURRENT_KEEP), images = emptyList())
        }
        for (i in fixed until msgs.size - 1) {
            if (total() <= contextBudget) return fixed
            if (i == newest) continue
            val m = msgs[i]
            if (isToolOut(m)) msgs[i] = m.copy(content = AgentPrompt.ELIDED, images = emptyList())
        }
        // 3. earlier turns' outputs → stub
        for (i in start until (fixed - 1).coerceAtLeast(start)) {
            if (total() <= contextBudget) return fixed
            val m = msgs[i]
            if (isToolOut(m)) msgs[i] = m.copy(content = AgentPrompt.ELIDED, images = emptyList())
        }
        // 3.5（3.7.188）：早先轮次里 write 工具调用携带的整段文件内容已经写入磁盘，继续留在上下文里
        // 会快速吃光窗口、让后续续写还没写几轮就再次撞到输出上限。只保留路径、append 和一句省略说明，
        // 最近一次写入调用保持原样，避免模型忘记自己刚写到哪。
        val lastAssistant = msgs.indexOfLast { it.role == PromptMessage.ASSISTANT }
        for (i in start until lastAssistant.coerceAtLeast(start)) {
            if (total() <= contextBudget) return fixed
            val m = msgs[i]
            if (m.role != PromptMessage.ASSISTANT) continue
            val compact = shortenHistoryWrite(m.content) ?: continue
            msgs[i] = m.copy(content = compact)
        }
        // 4. drop whole rounds, oldest first
        while (total() > contextBudget && fixed - start > 1) {
            msgs.removeAt(start); fixed--
            while (fixed - start > 1 && !isRequest(msgs[start])) { msgs.removeAt(start); fixed-- }
        }
        if (msgs.size != before) android.util.Log.i(AGENT_TAG, "fit dropped ${before - msgs.size} msgs")
        return fixed
    }

    private fun isRequest(m: PromptMessage) = m.role == PromptMessage.USER && !m.content.startsWith("<tool_response>")

    /** 3.7.188：早先的 write/write_file 调用只保留 path、append 与省略说明，避免历史代码内容反复占用上下文。 */
    private fun shortenHistoryWrite(text: String): String? {
        if (text.length <= 2400) return null
        val lower = text.lowercase()
        val isWrite = lower.contains("\"write\"") || lower.contains("\"write_file\"") ||
            lower.contains("tool=write") || lower.contains("<write") || lower.contains("write(")
        if (!isWrite || !lower.contains("\"content\"") && !lower.contains("content=")) return null
        val path = Regex("\"(?:path|file|file_path|filename|name)\"\\s*:\\s*\"([^\"]+)\"")
            .find(text)?.groupValues?.getOrNull(1)
            ?: Regex("path\\s*=\\s*\"([^\"]+)\"").find(text)?.groupValues?.getOrNull(1)
            ?: "文件"
        val append = Regex("\"append\"\\s*:\\s*true|append\\s*=\\s*true", RegexOption.IGNORE_CASE).containsMatchIn(text)
        val safePath = path.replace("\\", "\\\\").replace("\"", "\\\"")
        return "```tool\n{\"tool\":\"write\",\"args\":{\"path\":\"$safePath\",\"append\":$append,\"content\":\"…(本轮写入的长内容已保存到文件，历史中省略以节省上下文；文件当前内容以磁盘为准)…\"}}\n```"
    }

    companion object {
        const val FORMAT_ERROR = "格式错误"
        /** step timing + raw-output log tag (adb logcat -s IrisAgent). */
        const val AGENT_TAG = "IrisAgent"
        /** Characters of an earlier turn's tool output kept before it is stubbed out. */
        const val EARLIER_KEEP = 600
        /** 3.7.193: 本轮旧工具输出先保留的开头长度，避免直接清空让模型误以为没读过文件。 */
        const val CURRENT_KEEP = 1800
        /** 3.7.193: 真正会修改工作区文件的工具（用于网页任务无进展保护）。 */
        val MUTATING_TOOLS = AgentOutput.WRITE_TOOLS + setOf("edit", "edit_file", "tidy")
        /** 3.7.48: rough tokens one attached image (browser screenshot) costs in the context budget. */
        const val IMAGE_TOKENS = 320

        /** Head of a `<tool_response>` block, closed again, with a marker that text was cut. */
        fun shortenToolOutput(block: String, keep: Int): String {
            val body = block.removePrefix("<tool_response>").removeSuffix("</tool_response>").trim()
            if (body.length <= keep) return block
            return "<tool_response>\n" + body.take(keep).trimEnd() + "\n…(shortened to save context)\n</tool_response>"
        }
        private val CHANGES = setOf(ToolRisk.WRITE, ToolRisk.DELETE)

        const val FALLBACK_HEAD = "（模型没有给出回答，以下是工具找到的结果）"
        const val FALLBACK_MAX = 1500

        /** Raw turn text with an unclosed `<think>` closed, so text appended after it is the answer. */
        fun closeThink(raw: String): String {
            val t = raw.trimEnd()
            val open = t.lastIndexOf("<think>", ignoreCase = true)
            val close = t.lastIndexOf("</think>", ignoreCase = true)
            return when {
                open > close -> "$t\n</think>\n\n"
                t.isNotEmpty() -> "$t\n\n"
                else -> ""
            }
        }

        /**
         * what the user sees when the model said nothing after its tools: the newest
         * successful tool output (search hits with snippets, page text), header and truncation
         * notes removed, capped; or a short note naming the tools that ran.
         */
        fun fallbackAnswer(steps: List<AgentStep>): String {
            val last = steps.lastOrNull { it.status == StepStatus.OK && it.detail.isNotBlank() }
                ?: return "（模型没有给出回答。已运行：" + steps.joinToString("、") { it.title.ifBlank { it.tool } } + "。可以重试或换个问法。）"
            val body = last.detail.lines()
                .filterNot { it.startsWith("Search results for ") || it.startsWith("[TRUNCATED by the tool") || it.startsWith("Note: ") }
                .joinToString("\n").trim()
            val capped = if (body.length > FALLBACK_MAX) body.take(FALLBACK_MAX).trimEnd() + "…" else body
            return FALLBACK_HEAD + "\n\n" + capped
        }
    }
}

/** 2.7.4：静默重试时已显示正文的拼接（纯函数，单测）。 */
object AgentCarry {
    /**
     * [carry]（之前回合已流出的正文）放到 [shown] 的正文最前。[shown] 有「无开标签的 …</think>」时放在
     * 闭标签之后，免得被当成思考；其余情况放在最前（ThinkParser 把 <think> 前的文字算正文）。
     */
    fun join(carry: String, shown: String): String {
        val k = carry.trim()
        if (k.isEmpty()) return shown
        if (shown.isBlank()) return k
        val open = shown.indexOf("<think>", ignoreCase = true)
        val close = shown.indexOf("</think>", ignoreCase = true)
        if (close >= 0 && (open < 0 || open > close)) {
            val at = close + "</think>".length
            return shown.substring(0, at) + "\n\n" + k + "\n\n" + shown.substring(at).trimStart()
        }
        return k + "\n\n" + shown
    }
}


/** 3.7.105: 写/改代码的工具卡片展开后直接显示写入的代码（而不是只显示 OK: created ...），最多保留 6000 字预览。 */
/** 3.7.109：流式写文件时只展示一张临时 RUNNING 卡；正式步骤解析出来后会被替换。 */
/** 3.7.133：最近调用签名尾部是否出现周期 2–4 的重复循环（例如 A,B,A,B,A,B 或 A,B,C,A,B,C,A,B,C）。 */
/** 3.7.188：判断 path 是否指向本次一次成稿正在写的目标文件。 */
private fun isActiveWebTarget(path: String?, env: ToolEnv): Boolean {
    val target = env.webWriteTarget?.takeIf { it.isNotBlank() } ?: return false
    val p = path?.takeIf { it.isNotBlank() } ?: return false
    fun norm(s: String) = s.trim().trim('"', '\'', '`').replace('\\', '/').removePrefix("./").trimStart('/')
    if (norm(p) == norm(target)) return true
    val a = runCatching { env.sandbox.resolve(p).canonicalFile }.getOrNull() ?: return false
    val b = runCatching { env.sandbox.resolve(target).canonicalFile }.getOrNull() ?: return false
    return a == b
}

private fun fileLineCount(f: java.io.File): Int =
    runCatching { f.useLines { it.count() } }.getOrDefault(0)

private fun webTargetIncomplete(path: String, env: ToolEnv): Boolean {
    val f = runCatching { env.sandbox.resolve(path) }.getOrNull() ?: return false
    if (!f.isFile || f.length() == 0L) return false
    val text = runCatching { f.readText() }.getOrNull() ?: return false
    return !text.contains("</html", ignoreCase = true) ||
        (Regex("(?is)<svg[\\s>]").containsMatchIn(text) && !text.contains("</svg>", ignoreCase = true))
}

/**
 * 3.7.188：截断的 write 丢掉 append=true 时，若目标是已有半成品、且截出的开头不是从头整页重写，
 * 则把它当作追加，避免被 webOverwriteGuard 拒绝后反复重试直到判重复/卡死。
 */
private fun shouldSalvageCutAsAppend(path: String?, kept: String, env: ToolEnv): Boolean {
    if (!isActiveWebTarget(path, env) || kept.isBlank()) return false
    val f = runCatching { env.sandbox.resolve(path!!) }.getOrNull() ?: return false
    if (!f.isFile || f.length() == 0L) return false
    val head = kept.trimStart()
    if (head.startsWith("<!DOCTYPE", true) || head.startsWith("<html", true)) return false
    val first = runCatching { f.bufferedReader().use { it.readLine() } }.getOrNull()?.trim().orEmpty()
    if (first.length >= 12 && head.startsWith(first)) return false
    return true
}

private fun appendFormatNote(path: String, lines: Int): String =
    "续写已有文件 $path 时必须把 append=true 写在 content 前面（当前文件约 $lines 行）：\n" +
        "{\"path\":\"$path\",\"append\":true,\"content\":\"从第 ${lines + 1} 行开始的剩余代码\"}\n" +
        "如果 append=true 写在 content 后面，content 太长被输出限制截断时 append 会丢失，调用会被当成整页覆盖而失败。"

private fun hasRepeatingCycle(sigs: List<String>): Boolean {
    for (p in 2..4) {
        if (sigs.size < p * 3) continue
        val tail = sigs.takeLast(p * 3)
        var ok = true
        for (i in p until tail.size) if (tail[i] != tail[i - p]) { ok = false; break }
        if (ok) return true
    }
    return false
}

private fun liveWriteStep(raw: String, stepIndex: Int): AgentStep? {
    val parsed = runCatching { ToolCallParser.parse(raw) }.getOrNull() as? ParsedReply.Call
    // 3.7.123：裸 Python 风格 `write(path="…", content="…` 还没闭合时 parse 会当正文，
    // 这里改用 partialCall 提前显示「正在写入」卡（也顺便把字面 \n 解码成换行）。
    val partial = if (parsed == null) ToolCallParser.partialCall(raw) else null
    val call = parsed?.call ?: partial?.call ?: return null
    val before = parsed?.before ?: partial?.before.orEmpty()
    val name = call.name
    if (name !in AgentOutput.WRITE_TOOLS && name != "edit" && name != "edit_file") return null
    val detail = codePreview(call) ?: return null
    return AgentStep(
        id = "live-write-$stepIndex",
        tool = name,
        args = Args.summary(call.args),
        result = "正在写入…",
        status = StepStatus.RUNNING,
        detail = detail,
        lead = before.trim(),
        title = StepTitle.of(name, call.args),
    )
}

private fun codePreview(call: ToolCall): String? {
    val name = call.name
    if (name != "write_file" && name != "write" && name != "edit_file" && name != "edit") return null
    val path = Args.str(call.args, "path", "file", "file_path", "filename").orEmpty()
    val body = if (name == "edit_file" || name == "edit") {
        val old = AgentOutput.repairEscapedText(Args.str(call.args, "old", "old_string", "old_text", "search", "find").orEmpty())
        val new = AgentOutput.repairEscapedText(Args.str(call.args, "new", "new_string", "new_text", "replace", "replacement").orEmpty())
        if (old.isNotEmpty()) "--- 原文\n$old\n\n+++ 改为\n$new" else new
    } else {
        AgentOutput.repairEscapedText(Args.str(call.args, "content", "text", "data").orEmpty())
    }
    if (body.isBlank()) return null
    val lines = body.count { it == '\n' } + 1
    val cap = 6000
    val shown = if (body.length > cap) body.take(cap) + "\n…（预览已截断，完整内容共 $lines 行 / ${body.length} 字，已写入 $path）" else body
    return "文件：$path（$lines 行）\n$shown"
}


/** 3.7.152：比较 read 参数与上限文件时用的文件名键（兼容相对路径/子目录写法）。 */
private fun fileKey(path: String): String = path.trim().replace('\\', '/').substringAfterLast('/').lowercase()
