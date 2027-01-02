package com.iris.localai.ui.chat


import kotlinx.coroutines.ensureActive
import com.iris.localai.I18n
import com.iris.localai.R
import com.iris.localai.agent.core.AgentCallbacks
import com.iris.localai.agent.core.AgentLoop
import com.iris.localai.agent.core.AgentModel
import com.iris.localai.agent.core.AgentOutcome
import com.iris.localai.agent.core.AgentOutput
import com.iris.localai.agent.core.AgentPrompt
import com.iris.localai.agent.core.AgentStep
import com.iris.localai.agent.core.AgentStop
import com.iris.localai.agent.core.FastReply
import com.iris.localai.agent.core.GenuiNative
import com.iris.localai.agent.core.GoalIntent
import com.iris.localai.agent.core.Args
import com.iris.localai.agent.core.BatchPlanner
import com.iris.localai.agent.core.ModelTurn
import com.iris.localai.agent.core.PermissionPolicy
import com.iris.localai.agent.core.StepStatus
import com.iris.localai.agent.core.ToolCall
import com.iris.localai.agent.core.ToolCallParser
import com.iris.localai.agent.core.UserDecision
import com.iris.localai.agent.mcp.McpTool
import com.iris.localai.agent.tools.AgentTool
import com.iris.localai.agent.tools.AgentTools
import com.iris.localai.agent.tools.ChunkLlm
import com.iris.localai.agent.tools.GenerateImageTool
import com.iris.localai.agent.tools.ImageSearchTool
import com.iris.localai.data.AttachmentKind
import com.iris.localai.data.GenerationStats
import com.iris.localai.data.plusPass
import com.iris.localai.data.ModelFormat
import com.iris.localai.data.TurnRefKind
import com.iris.localai.service.GenerationMonitor
import com.iris.localai.service.GenerationService
import com.iris.localai.util.ContextPlan
import com.iris.localai.util.DeliverableIntent
import com.iris.localai.util.TokenEstimator
import com.iris.localai.util.diagnostics.Activity
import com.iris.localai.util.diagnostics.SystemStatus
import com.iris.localai.util.streaming.ReplyTimer
import com.iris.localai.util.streaming.StopTokenFilter
import com.iris.localai.voice.AgentVoiceStream
import com.iris.localai.voice.VoiceCues
import com.iris.localai.voice.VoiceStyle
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.iris.localai.IrisApp
import com.iris.localai.memory.kindFor
import com.iris.localai.data.ChatMessage
import com.iris.localai.data.Conversation
import com.iris.localai.data.LocalModel
import com.iris.localai.data.Role
import com.iris.localai.engine.EngineState
import com.iris.localai.engine.GenEvent
import com.iris.localai.engine.PromptMessage
import com.iris.localai.engine.Requester
import com.iris.localai.engine.StopReason
import com.iris.localai.util.thinking.StreamingThinkSplitter
import com.iris.localai.util.thinking.ThinkParser
import com.iris.localai.util.streaming.StopPolicy
import com.iris.localai.voice.Dictation
import com.iris.localai.voice.PcmPlayer
import com.iris.localai.voice.VoiceChatBridge
import com.iris.localai.voice.VoiceController
import com.iris.localai.util.streaming.SentenceSplitter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.iris.localai.ui.chat.ChatViewModel.Companion.FRAME_MS
import com.iris.localai.ui.chat.ChatViewModel.Companion.GEN_TAG
import com.iris.localai.ui.chat.ChatViewModel.Companion.AGENT_MAX_NEW
import com.iris.localai.ui.chat.ChatViewModel.PermissionAsk
import com.iris.localai.ui.chat.ChatViewModel.AgentTranscript

// split out of ChatViewModel.kt unchanged (extensions on ChatViewModel) — 智能体 turns: the agent loop, tool previews, continued transcripts, queued notes.


// 3.7.142：流式提前拦截「write 整页重写已有网页文件」——以前模型会把 4000~6000 字整页内容全生成完，
// 到工具执行时才被 webOverwriteGuard 拒绝，白算一遍（用户看到「写失败」前已经浪费几分钟）。
// 在生成到 write 调用的 path 参数时就能判断目标是否是已存在的 .html/.js/.css：是则立刻取消本次生成，
// 合成一个空的 write 调用交给 webOverwriteGuard 返回「改用 edit」的提示，模型下一轮直接 edit 原文件。
private val EARLY_WRITE_CALL = Regex("(?s)(?:\"(?:tool|name|tool_name)\"\\s*:\\s*\"(?:write|write_file)\"|\\bwrite(?:_file)?\\s*\\(|<function\\s*=\\s*\"?write(?:_file)?\"?\\s*>)")
private val EARLY_JSON_PATH = Regex("\"path\"\\s*:\\s*\"([^\"]{1,240})\"")
private val EARLY_PY_PATH = Regex("[,({\\s]\\s*(?:path|file|file_path|filename)\\s*=\\s*[\"']([^\"']{1,240})[\"']")
private val EARLY_XML_PATH = Regex("(?is)<parameter\\s*(?:=\\s*|name\\s*=\\s*)[\"']?(?:path|file|file_path|filename)[\"']?\\s*>(.*?)<\\s*/\\s*parameter\\s*>")
private val EARLY_APPEND = Regex("\"(?:append|mode)\"\\s*:\\s*(?:true|\"append\")|\\bappend\\s*=\\s*(?:true|True)")

private fun normalizeRelPath(path: String): String =
    path.trim().trim('"', '\'', '`').replace('\\', '/').removePrefix("./").removePrefix("/")

private fun earlyBlockedWebWrite(raw: String, root: java.io.File, exemptTarget: String? = null): String? {
    val m = EARLY_WRITE_CALL.find(raw) ?: return null
    val from = m.range.first
    val seg = raw.substring(from, minOf(raw.length, from + 900))
    if (EARLY_APPEND.containsMatchIn(seg)) return null
    val path = EARLY_JSON_PATH.find(seg)?.groupValues?.get(1) ?: EARLY_PY_PATH.find(seg)?.groupValues?.get(1) ?: EARLY_XML_PATH.find(seg)?.groupValues?.get(1) ?: return null
    val clean = normalizeRelPath(path)
    if (clean.isEmpty() || clean.contains("..")) return null
    // 3.7.173 关键修复：一次成稿目标不能再按「前 900 字里没看到 append」就提前截断。
    // 模型按提示写 write(path="index.html", content="…很长的剩余代码…", append=true)，append 在 content 之后，
    // 早期只看 900 字必然看不到，结果把合法的 append=true 续写误判成整页重写，模型反复重试都失败。
    // 这个目标交给完整生成后的 webOverwriteGuard 按真实 append 参数处理。
    val exempt = exemptTarget?.let { normalizeRelPath(it) }
    if (exempt != null && clean == exempt) return null
    // 3.7.168：其他已有网页源文件的整页 write 仍可提前截断，避免生成 13KB+ 正文后才被拒绝。
    val ext = clean.substringAfterLast('.', "").lowercase()
    if (ext !in setOf("html", "htm", "xhtml", "js", "css")) return null
    val f = java.io.File(root, clean)
    return if (f.isFile && f.length() > 0L) clean else null
}

internal fun ChatViewModel.agentPreview(tool: AgentTool, call: ToolCall): String {
    val a = call.args
    val path = Args.str(a, "path", "file", "file_path", "filename")
    return when (tool.name) {
        "write_file" -> "文件：$path\n内容（${com.iris.localai.agent.core.Args.str(a, "content", "text", "data")?.length ?: 0} 字）：\n" +
            (Args.str(a, "content", "text", "data") ?: "").take(400)
        "edit_file" -> I18n.s(R.string.chat_5691f8, path) + (Args.str(a, "old", "old_string", "old_text", "search", "find") ?: "").take(200) +
            I18n.s(R.string.chat_d2bc44) + (Args.str(a, "new", "new_string", "new_text", "replace", "replacement") ?: "").take(200)
        "delete_file" -> I18n.s(R.string.chat_469651, path)
        // 3.7.1 新工具
        "write" -> "文件：$path\n内容（${Args.str(a, "content", "text", "data")?.length ?: 0} 字）：\n" + (Args.str(a, "content", "text", "data") ?: "").take(400)
        "edit" -> I18n.s(R.string.chat_5691f8, path) + (Args.str(a, "old", "old_string", "old_text", "search", "find") ?: "").take(200) +
            I18n.s(R.string.chat_d2bc44) + (Args.str(a, "new", "new_string", "new_text", "replace", "replacement") ?: "").take(200)
        "tidy" -> if (com.iris.localai.agent.tools.TidyTool.action(a) == "move")
            I18n.s(R.string.b371_preview_move, Args.str(a, "path", "from", "src", "source").orEmpty(), Args.str(a, "to", "dest", "destination", "target", "new_path", "new_name").orEmpty())
            else I18n.s(R.string.chat_469651, Args.str(a, "path", "from", "src", "source").orEmpty()) + I18n.s(R.string.b371_preview_undo)
        "web_fetch" -> I18n.s(R.string.chat_7caf26) + (Args.str(a, "url", "link", "href") ?: "")
        "memory" -> com.iris.localai.agent.tools.memoryPreview(call)
        else -> if (tool is McpTool) I18n.s(R.string.chat_e5c66d, tool.server.name, tool.server.url, tool.info.name) +
            Args.summary(a, 300) + I18n.s(R.string.chat_afc4c6) else Args.summary(a, 300)
    }
}

/**
 * 智能体 reply: [com.iris.localai.agent.core.AgentLoop] with the loaded engine as its model.
 * Each model turn streams into the bubble (the call block hidden); tool steps are stored on
 * the message ([ChatMessage.agentSteps]) and drawn as cards. Only the final answer goes back
 * into later turns' history (small context windows).
 */
/** 3.7.112：智能体流式文本刷新间隔（帧时间）；普通聊天仍用 FRAME_MS。 */
private const val AGENT_FRAME_MS = 80L
/** 3.7.112：Activity.phaseOf 的全串正则扫描节流。 */
private const val AGENT_PHASE_MS = 250L

internal suspend fun ChatViewModel.runAgentReply(reply: ChatMessage, voiceOut: ((String) -> Unit)? = null, only: Set<String>? = null) {
    ensureTranscripts() // 3.6.4
    GenerateImageTool.imageStyle = cardOf(conversation.value)?.bindImageStyle.orEmpty()
    val s = c.settings.current
    val ag = c.agent.settings.current
    val ready = c.engine.state.value as? EngineState.Ready
    val details = ready?.details
    val eff = c.engine.effective()
    // a spoken run answers without reasoning (as the plain voice reply always did).
    val lastUserFast = conversation.value.messages.lastOrNull { it.role == Role.USER }
    val fastReply = com.iris.localai.agent.core.FastReply.noThink(lastUserFast?.content.orEmpty(), !lastUserFast?.attachments.isNullOrEmpty())
    // 3.7.170：撤销 3.7.85 对 MobiInfer 智能体强制关闭思考的提速逻辑。持续/智能体模式仍按用户的
    // 思考开关走：默认开启，每轮工具调用前会先思考，画页面/写代码质量更好（代价是更慢、更热）。
    val mobiAgent = ready?.model?.format == ModelFormat.MOBI
    // 持续模式（设置开关、长按档位条或 /持续 /goal）一律强制思考；用户明确要求持续模式必须按最高思考运行，
    // 不受之前保存的思考关闭状态影响（也不会每轮再弹开关）。
    val continuousForceThink = details?.supportsThinking != false && (ag.continuousMode ||
        com.iris.localai.agent.core.GoalIntent.isContinuousCommand(lastUserFast?.content.orEmpty()) ||
        com.iris.localai.agent.core.GoalIntent.isGoal(lastUserFast?.content.orEmpty()))
    val disableThinking = voiceOut != null || fastReply || (!eff.thinking && !continuousForceThink)
    var toolCues = 0
    // 边生成边开口: the answer turn is spoken sentence by sentence while it streams.
    val voiceStream = voiceOut?.let { AgentVoiceStream(it) }
    val prefix = if (details?.thinkingPrefilled == true && !disableThinking) "<think>" else ""
    val history = c.agent.history
    val memoryOn = c.agent.memorySettings.current.enabled
    // r5：对话模式里的手机指令只带 [only] 里的工具（phone），其余工具说明不进提示。
    // 3.7.100：用户这轮明确要生图时强制重查一次生图模型，避免刚启动/刚更新时 60 秒缓存里还是 false，generate_image 漏给模型。
    val lastUserForImage = conversation.value.messages.lastOrNull { it.role == Role.USER }
    val lastUserTextForMedia = lastUserForImage?.content.orEmpty().trim()
    val explicitImageNow = com.iris.localai.agent.core.PromptIntent.isImageRequest(
        lastUserTextForMedia,
        hasImage = lastUserForImage?.attachments.orEmpty().any { it.kind == AttachmentKind.IMAGE })
    val explicitVideoNow = com.iris.localai.agent.core.PromptIntent.isVideoRequest(lastUserTextForMedia)
    // 3.7.237：3.7.218 只按当前一句裁剪工具，会把「画质高点，动漫风格的」这类上一轮生成结果的续改短句
    // 当成普通聊天（只留 web，generate_video 被裁掉）。这里读取上一轮成功的媒体生成记录，保留对应工具。
    val priorMedia = TurnAgent.previousMediaTools(conversation.value.messages, lastUserForImage?.id)
    val refineMedia = if (!explicitImageNow && !explicitVideoNow) TurnAgent.followUpMediaTools(lastUserTextForMedia, priorMedia) else emptySet()
    val refineImageNow = TurnAgent.IMAGE in refineMedia
    val refineVideoNow = TurnAgent.VIDEO in refineMedia
    val imgRequestNow = explicitImageNow || refineImageNow
    val imageGenReady = if (imgRequestNow) c.agent.imageGenOnCached(fresh = true) else c.agent.imageGenOnCached()
    // 3.7.123：和生图一样——用户这轮明确要生成视频时强制重查一次视频模型，generate_video 不漏给模型。
    val videoRequestNow = explicitVideoNow || refineVideoNow
    val videoGenReady = if (videoRequestNow) c.agent.videoGenOnCached(fresh = true) else c.agent.videoGenOnCached()
    var tools = TurnAgent.tools(AgentTools.enabled(ag, history != null, memoryOn, c.agent.knowledge.nonEmptyCached(), imageGenReady, videoGenReady), { it.name }, ag.agentMode, only)
    val ctxTokens = details?.contextLength?.takeIf { it > 0 } ?: eff.contextLength
    // 3.7.188：去掉默认自动档的 3/8 输出上限；实际每次模型调用前还会按最新提示词重新计算额度。
    val maxNew = AgentOutput.maxNew(eff.maxNewTokens, ctxTokens, measured.value[conversation.value.id] ?: 0)
    // 3.7.170：低/中档思考在智能体循环里也按普通聊天的预算执行（低 1K、中 4K；高档/持续模式不额外限制）。
    val agentThinkBudget = if (disableThinking || continuousForceThink) 0
        else com.iris.localai.engine.ThinkLevel.budget(s.thinkLevel, s.thinkingBudget, details?.thinkEffort.orEmpty())
    val sampling = c.engine.samplingFor(disableThinking).copy(maxNewTokens = maxNew, contextShift = false)
    streamingId.value = reply.id
    val timer = ReplyTimer().also { liveTimer = it }
    // 3.7.153：纯问候/寒暄本地秒回——不组装智能体系统提示、工具定义和工作区，也不调用模型。
    // 之前「你好」也会带上约 9.5k token 的智能体提示走一次模型，既慢又把上下文直接顶到 10k。
    // 只处理整句就是寒暄的情况；带附件、技能/工具引用、角色卡、持续模式或「你好，帮我…」都不走这里。
    val fastGreeting = if (voiceOut == null && only == null && !ag.continuousMode && lastUserFast != null &&
        lastUserFast.attachments.isEmpty() && lastUserFast.refs.isEmpty() &&
        conversation.value.characterId == null && !GoalIntent.isGoal(lastUserFast.content) && !GoalIntent.isContinuousCommand(lastUserFast.content))
        FastReply.greetingReply(lastUserFast.content) else null
    if (fastGreeting != null) {
        val convIdFast = conversation.value.id
        val userFastText = lastUserFast!!.content.trim()
        timer.onText(fastGreeting)
        timer.finish()
        // 没有发请求，不产生提示词占用；只把这轮两条短消息的估算记进上下文条，避免残留上一轮的 10k。
        measured.update { it + (convIdFast to (TokenEstimator.estimate(userFastText) + TokenEstimator.estimate(fastGreeting))) }
        clearAgentTranscript(convIdFast)
        conversation.update { conv ->
            conv.copy(
                messages = conv.messages.map {
                    if (it.id == reply.id) it.copy(
                        content = fastGreeting,
                        agentSteps = emptyList(),
                        stats = null,
                        outputChars = timer.chars,
                        outputMs = 0L,
                        totalMs = 0L,
                        interrupted = false,
                        error = null,
                    ) else it
                },
                updatedAt = System.currentTimeMillis(),
            )
        }
        _stream.value = null
        if (streamingId.value == reply.id) streamingId.value = null
        _replyFinished.tryEmit(true)
        persist()
        return
    }
    // 3.7.218：「你能干嘛 / 有什么功能」直接用真实启用的能力本地生成文字介绍，不再把近 1 万 token 的
    // 智能体提示交给模型思考 9 秒多；也不会让上下文条因为这轮一下跳到 11k。
    val capabilityReplyNow = if (voiceOut == null && only == null && !ag.continuousMode && lastUserFast != null &&
        lastUserFast.attachments.isEmpty() && lastUserFast.refs.isEmpty() && conversation.value.characterId == null &&
        com.iris.localai.agent.core.PromptIntent.isCapabilityQuestion(lastUserFast.content))
        capabilityReply(tools, details?.supportsVision == true) else null
    if (capabilityReplyNow != null) {
        val convIdCap = conversation.value.id
        val userCapText = lastUserFast!!.content.trim()
        timer.onText(capabilityReplyNow)
        timer.finish()
        measured.update { it + (convIdCap to (TokenEstimator.estimate(userCapText) + TokenEstimator.estimate(capabilityReplyNow))) }
        clearAgentTranscript(convIdCap)
        conversation.update { conv ->
            conv.copy(
                messages = conv.messages.map {
                    if (it.id == reply.id) it.copy(
                        content = capabilityReplyNow,
                        agentSteps = emptyList(),
                        stats = null,
                        outputChars = timer.chars,
                        outputMs = 0L,
                        totalMs = 0L,
                        interrupted = false,
                        error = null,
                    ) else it
                },
                updatedAt = System.currentTimeMillis(),
            )
        }
        _stream.value = null
        if (streamingId.value == reply.id) streamingId.value = null
        _replyFinished.tryEmit(true)
        persist()
        return
    }
    var steps: List<AgentStep> = emptyList()
    /** 3.7.139：分批执行时前面批次已经展示过的步骤；回调里用 stepBase + steps 累计显示，避免新批次把旧卡片整块抽掉导致聊天列表上下猛跳。 */
    var stepBase: List<AgentStep> = emptyList()
    /** 3.7.139：分批执行时前面批次的文字报告，流式输出始终接在它后面，不再每批从头清空。 */
    var agentTextPrefix = ""
    var agentCalls = 0
    /** 3.7.123：分阶段制作网页时，状态胶囊显示当前阶段（而不是第 N 轮）。 */
    var webStagePrefix: String? = null
    /** 3.7.127：修复已有网页任务的 4 阶段进度（callbacks.onSteps 里推进）。 */
    var fixProgressHook: ((List<AgentStep>) -> Unit)? = null
    var fixStageNow = 0
    var outcome: AgentOutcome? = null
    var lastStats: GenerationStats? = null
    /** 3.7.208：本轮因上下文达到停止线而提前终止时记录的提示词占用，结束后续写回上下文胶囊。 */
    var contextFullAtTokens: Int? = null
    // 3.7.132：消息底部显示的 tok/s 覆盖整个智能体任务的所有生成回合，口径和 ReplyTimer 的
    // 字数/用时一致；lastStats 仍保留最后一次生成，用于 usage 记账。
    var runStats: GenerationStats? = null
    var cancelled = false
    var failure: String? = null
    val background = s.backgroundGeneration
    val convId = conversation.value.id
    if (background) {
        GenerationMonitor.begin(convId, conversation.value.title, stop = { stop() })
        GenerationService.start(getApplication())
    }
    fun setSteps(list: List<AgentStep>) {
        steps = list
        val raw = if (stepBase.isEmpty()) list else stepBase + list
        // 3.7.140：累计显示后，同一个计划（plan/todo）被模型反复 set/done 时会叠出多张同名“计划·分批次开发”卡片。
        // 同名计划只保留最后一张（里面是它最新的勾选状态），其余普通工具步骤原样累计。
        val lastPlan = HashMap<String, Int>()
        raw.forEachIndexed { i, s -> if (s.tool == "plan" || s.tool == "todo") lastPlan[s.title.ifBlank { s.tool }] = i }
        val shown = raw.filterIndexed { i, s ->
            val isPlan = s.tool == "plan" || s.tool == "todo"
            !isPlan || lastPlan[s.title.ifBlank { s.tool }] == i
        }
        conversation.update { conv -> conv.copy(messages = conv.messages.map { if (it.id == reply.id) it.copy(agentSteps = shown) else it }) }
    }
    // 3.7.173：model 闭包在 webBuild 计算之前创建；用可变引用把当前一次成稿目标传进去。
    var activeSingleShotTarget: String? = null
    // 3.7.188：默认直写网页任务（webSpec）也在流式阶段豁免目标文件的 append 检查，交给 AgentLoop 的截断补 append / 守卫纠偏处理。
    var activeWebTarget: String? = null
    val model = object : AgentModel {
      override suspend fun complete(messages: List<PromptMessage>, onText: (String) -> Unit): ModelTurn {
        val sb = StringBuilder()
        val stopFilter = StopTokenFilter()
        var cut = false
        var earlyBlockedPath: String? = null
        var done: GenEvent.Done? = null
        var lastPub = 0L
        var lastPhaseAt = 0L
        promptLog.record(reply.id, messages)
        agentCalls++
        // 3.7.176：每轮生成开始清掉上一轮流式预览，恢复思考文字显示的流式更新时不把旧轮内容叠进来。
        if (_stream.value != null) _stream.value = null
        voiceStream?.startTurn()
        val stepTag = webStagePrefix.orEmpty()
        act(stepTag + I18n.s(R.string.chat_8a3813))
        val promptTokensNow = messages.sumOf { TokenEstimator.message(it.content) + it.images.size * 320 }
        // 3.7.208：每轮调用模型前把实际提示词占用写进上下文胶囊，长任务进行中也能实时看到进度。
        if (ctxTokens > 0) measured.update { it + (conversation.value.id to promptTokensNow) }
        // 3.7.208：上下文达到 98% 视为已满——停止继续调用模型，直接把提示写进回复并更新进度条，不再硬挤/反复压缩。
        if (AgentOutput.isContextFull(promptTokensNow, ctxTokens)) {
            contextFullAtTokens = promptTokensNow
            val pct = (promptTokensNow.toLong() * 100 / ctxTokens).coerceIn(0, 100).toInt()
            val msg = "⚠️ 上下文已满：当前提示词约 ${promptTokensNow} tokens（$pct% / $ctxTokens），已停止继续调用模型，避免挤爆上下文或反复压缩。" +
                "请点输入框上方的上下文胶囊，选择「压缩上下文」或「从这里开始新上下文」后再回复「继续」。"
            android.util.Log.w(GEN_TAG, "context full stop: prompt=$promptTokensNow limit=$ctxTokens pct=$pct")
            return ModelTurn(msg, error = "上下文已满（$pct%），已停止")
        }
        // 3.7.188：按本轮真实提示词占用重新计算当前这一轮还能安全输出多少 token，
        // 避免沿用入口处固定额度导致后续工具轮次剩余上下文不足时再次被截断。
        val turnMaxNew = AgentOutput.maxNew(eff.maxNewTokens, ctxTokens, promptTokensNow)
        replyWatchdog?.prompt(promptTokensNow)
        // 3.7.1 read 图片：只留最新一张、缩到识图尺寸（外部模型给原图）；看不了图的模型去掉
        val toolSeen = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.iris.localai.agent.core.ToolImages.prepare(messages, details?.supportsVision == true) { path ->
                if (ready?.model?.isRemote == true) path
                else com.iris.localai.util.io.Attachments.visionCopy(path, com.iris.localai.util.VisionPrompt.maxSide(details?.visionMaxSide ?: 0, c.settings.current.visionSide))
            }
        }
        // 3.7.170：智能体/持续模式恢复思考后，低/中档到预算就停掉思考，再以关闭思考的方式续写答案或工具调用；
        // 高档和持续模式 budget=0，不额外限制思考长度。第二轮的输出接在 sb 后面，由 ThinkParser 正常解析。
        // 3.7.185：模型推理前释放后台隐藏的本地预览 WebView，避免打开网页后下轮预填充因可用内存不足被拒。
        // 3.7.186：本轮带截图/图片时更早释放（900 MiB 触发、等到 700 MiB），降低视觉编码 500 failed to process image 的概率。
        runCatching {
            if (toolSeen.any { it.images.isNotEmpty() }) c.agent.browser.releaseMemoryForModel(thresholdMiB = 900L, targetMiB = 700L)
            else c.agent.browser.releaseMemoryForModel()
        }
        var pass = 0
        while (true) {
            // 3.7.183/3.7.188：思考预算不能挤占正文/工具调用/代码写入——先给本轮动态输出额度 turnMaxNew 和提示词预留空间，剩余才给思考。
            val thinkRoom = (ctxTokens - promptTokensNow - turnMaxNew - 128).coerceAtLeast(0)
            val passBudget = if (pass == 0 && agentThinkBudget > 0) agentThinkBudget.coerceAtMost(thinkRoom) else 0
            val passMeter = if (pass == 0 && passBudget > 0) {
                com.iris.localai.util.thinking.ThinkingBudget(passBudget, turnMaxNew, details?.thinkingPrefilled == true)
            } else null
            val passFilter = if (pass == 0) stopFilter else StopTokenFilter()
            var budgetVerdict: com.iris.localai.util.thinking.ThinkingBudget.Verdict? = null
            val passSampling = when {
                pass > 0 -> c.engine.samplingFor(true).copy(maxNewTokens = turnMaxNew, contextShift = false)
                passMeter != null -> sampling.copy(maxNewTokens = passMeter.engineLimit())
                else -> sampling.copy(maxNewTokens = turnMaxNew)
            }
            c.engine.generate(withImages(toolSeen), passSampling, Requester.CHAT, engineOwner).collect { ev ->
                when (ev) {
                    is GenEvent.Piece -> {
                        GenerationMonitor.tick()
                        replyWatchdog?.output()
                        if (passMeter != null && budgetVerdict == null) {
                            val v = passMeter.onPiece(ev.text)
                            if (v != com.iris.localai.util.thinking.ThinkingBudget.Verdict.NONE) {
                                budgetVerdict = v
                                android.util.Log.i(GEN_TAG, "agent thinking budget: $v (thinking≈${passMeter.thinkingPieces}/${passMeter.budget}, answer≈${passMeter.answerPieces}/${passMeter.answerLimit})")
                                c.engine.cancel(engineOwner)
                            }
                        }
                        if (cut) return@collect
                        val clean = passFilter.push(ev.text)
                        if (passFilter.stopped) { cut = true; c.engine.cancel(engineOwner) }
                        if (clean.isNotEmpty()) {
                            timer.onText(clean)
                            sb.append(clean)
                            val fullSoFar = prefix + sb
                            // 3.7.142：一旦看到 write 调用的 path 指向已存在的网页源文件，立刻停住（不等几千字正文生成完）。
                            // 3.7.170：思考内容里可能只是提到修改哪个文件，只看 </think> 之后的真实工具调用。
                            if (earlyBlockedPath == null) earlyBlockedWebWrite(
                                ToolCallParser.outsideThink(fullSoFar), c.agent.sandbox.root,
                                exemptTarget = activeSingleShotTarget ?: activeWebTarget,
                            )?.let { p ->
                                earlyBlockedPath = p
                                cut = true
                                c.engine.cancel(engineOwner)
                                android.util.Log.i(GEN_TAG, "early block whole-page write: $p (${sb.length} chars streamed)")
                            }
                            // A complete call: stop here, the rest would be the model inventing the result.
                            // 只有新片段可能闭合调用（含 > ) } ] ` 或换行）时才扫描整段，避免每个 token 都 O(n) 重扫。
                            if (!cut && clean.any { it in CALL_END_CHARS }) ToolCallParser.callEnd(prefix + sb)?.let { end ->
                                sb.setLength((end - prefix.length).coerceIn(0, sb.length)); cut = true; c.engine.cancel(engineOwner)
                            }
                            val now = System.currentTimeMillis()
                            // 3.7.112：本地长回复智能体的主进程刷新降到 ~12.5fps；phaseOf 全串正则单独 250ms 节流，
                            // 减少每帧整段扫描 / Compose 重排的 CPU、GPU 负载（模型推理不受影响）。
                            if (cut || now - lastPub >= AGENT_FRAME_MS) {
                                val full = prefix + sb
                                lastPub = now; onText(full)
                                voiceStream?.update(ThinkParser.parse(full, expectThinking = prefix.isNotEmpty()).answer)
                                if (cut || now - lastPhaseAt >= AGENT_PHASE_MS) {
                                    lastPhaseAt = now
                                    act(stepTag + Activity.phaseOf(full))
                                }
                            }
                        }
                    }
                    is GenEvent.Done -> {
                        if (!cut) sb.append(passFilter.flush())
                        done = if (budgetVerdict == com.iris.localai.util.thinking.ThinkingBudget.Verdict.ANSWER_EXHAUSTED)
                            ev.copy(reason = StopReason.MAX_TOKENS) else ev
                        lastStats = ev.stats
                        runStats = runStats.plusPass(ev.stats)
                    }
                }
            }
            if (budgetVerdict == com.iris.localai.util.thinking.ThinkingBudget.Verdict.THINKING_EXHAUSTED && pass == 0 && !cut) {
                val parts = ThinkParser.parse(prefix + sb, expectThinking = prefix.isNotEmpty())
                sb.append(com.iris.localai.util.thinking.ThinkOnlyPolicy.bridge(parts))
                onText(prefix + sb)
                pass = 1
                continue
            }
            break
        }
        onText(prefix + sb)
        voiceStream?.update(ThinkParser.parse(prefix + sb, expectThinking = prefix.isNotEmpty()).answer)
        // 3.7.142：提前拦截时把流式内容替换成一个极小的 write(path, content="") 调用，让 webOverwriteGuard
        // 立刻回「禁止整页覆盖，请用 edit/read」；原调用里 4000+ 字正文不再生成。
        earlyBlockedPath?.let { p ->
            // 3.7.173：一次成稿目标已有半成品时，模型又发来不带 append 的整页 write：
            // 不再合成一次「写入失败」的工具卡让模型在循环里撞墙，直接结束本轮，由外层用全新的 append 续写提示接手。
            val oneShotTarget = activeSingleShotTarget
            if (oneShotTarget != null && normalizeRelPath(p) == normalizeRelPath(oneShotTarget)) {
                val root = c.agent.sandbox.root
                val info = WebBuild.fileInfo(root, oneShotTarget)
                if (info != null && info.lines > 0 && !WebBuild.looksComplete(root, oneShotTarget)) {
                    android.util.Log.i(GEN_TAG, "whole-page write on partial one-shot target -> hand to append continuation: $p")
                    return ModelTurn("继续补齐 $oneShotTarget 的剩余代码：write(path=\"$oneShotTarget\", append=true, content=\"从文件末尾开始的剩余代码\")（append=true 必须写在 content 前面）。", truncated = false)
                }
            }
            val before = ToolCallParser.visibleText(prefix + sb).trim()
            val q = p.replace("\\", "\\\\").replace("\"", "\\\"")
            val synth = (if (before.isNotEmpty()) before + "\n" else "") +
                "```tool\n{\"tool\":\"write\",\"args\":{\"path\":\"$q\",\"content\":\"\"}}\n```"
            android.util.Log.i(GEN_TAG, "whole-page write aborted early: $p saved ${sb.length} chars")
            return ModelTurn(synth, truncated = false)
        }
        val d = done
        // first-token diagnostics — prefill is everything before the first token.
        android.util.Log.i("IrisAgent", "turn done: prefill=${lastStats?.prefillMs ?: -1}ms gen=${lastStats?.generateMs ?: -1}ms len=${sb.length}")
        if (d != null && d.reason == StopReason.CANCELLED && !cut) throw kotlinx.coroutines.CancellationException("stopped by user")
        return ModelTurn(
            prefix + sb.toString(),
            error = d?.takeIf { it.reason == StopReason.ERROR && sb.isBlank() }?.let { it.error ?: I18n.s(R.string.chat_7f7de8) },
            truncated = !cut && (d?.reason == StopReason.MAX_TOKENS || d?.reason == StopReason.CONTEXT_FULL),
        )
      }
    }
    val callbacks = object : AgentCallbacks {
        override suspend fun confirm(tool: AgentTool, call: ToolCall): UserDecision {
            // no dialog in a voice call — decline, and say it needs the screen.
            if (voiceOut != null) {
                voiceCue?.invoke(VoiceCues.CONFIRM_ON_SCREEN)
                notice.value = I18n.s(R.string.chat_ba2bd4, tool.label)
                return UserDecision.DENY
            }
            val d = kotlinx.coroutines.CompletableDeferred<UserDecision>()
            _stream.value = null
            _permissionAsk.value = PermissionAsk(tool.label, tool.name, agentPreview(tool, call), d, null)
            try { return d.await() } finally { if (_permissionAsk.value?.answer === d) _permissionAsk.value = null }
        }
        override fun onSteps(steps: List<AgentStep>) {
            // 3.7.177：进入工具执行/写入预览时收起上一轮思考流；步骤更新期间不再恢复，避免「思考中」反复消失又出现。
            if (steps.isNotEmpty() && _stream.value != null) _stream.value = null
            setSteps(steps)
            fixProgressHook?.invoke(steps)
            val run = steps.lastOrNull()?.takeIf { it.status == StepStatus.RUNNING || it.status == StepStatus.ASKING }
            val t = run?.let { r -> AgentTools.byName(r.tool) }
            SystemStatus.update { it.copy(tool = t?.label ?: run?.tool, toolGroup = t?.group?.name, stepsDone = steps.count { st -> st.status == StepStatus.OK }) }
            steps.lastOrNull()?.let { st ->
                val label = AgentTools.all.firstOrNull { it.name == st.tool }?.label ?: st.tool
                when (st.status) {
                    StepStatus.ASKING -> act(I18n.s(R.string.chat_f2aede, label))
                    StepStatus.RUNNING -> act(st.title.ifBlank { label } + st.result.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty())
                    else -> {}
                }
            }
        }
        override fun onText(text: String) {
            // 3.7.176：恢复智能体/持续模式生成中的流式文字，否则界面只显示空的「思考中」看不到思考文字。
            // 3.7.177：正在执行工具/流式写文件时不要再往主思考块塞流式文字，否则工具卡下方会反复闪出
            // 空的「思考中」；步骤结束后下一轮生成会由 complete() 清旧预览并重新流式显示。
            val activeStep = steps.lastOrNull()?.status.let { it == StepStatus.RUNNING || it == StepStatus.ASKING }
            if (activeStep) {
                if (_stream.value != null) _stream.value = null
                return
            }
            // 3.7.219：智能体/持续模式也流式显示最终正文（不只是思考块）。AgentLoop 传来的 text 已经过
            // ToolCallParser.visibleText 过滤：思考块保留，工具调用 JSON 会被隐藏；若模型先说了过程性正文
            // 又发工具调用，工具步骤开始时 onSteps 会清掉预览，不会把调用内容留在正文里。
            val preview = agentStreamPreview(text, thinkingEnabled = !disableThinking)
            if (preview != null) {
                _stream.value = StreamingText(reply.id, agentTextPrefix + preview)
            } else if (_stream.value != null) {
                _stream.value = null
            }
        }
        override fun onAlwaysAllowCall(tool: AgentTool, call: ToolCall) {
            // 总是允许 on an MCP tool trusts its whole server.
            if (tool is McpTool) c.agent.mcp.allowAlways(tool.server.id) else onAlwaysAllow(tool)
        }
        override fun onAlwaysAllow(tool: AgentTool) {
            c.agent.settings.update { PermissionPolicy.afterDecision(it, tool, UserDecision.ALWAYS_ALLOW) }
        }
        override fun onWorkspaceChanged() = c.agent.changed()
        override fun onMemoryChanged() = c.agent.memoryChanged()
        override suspend fun beforeTool(tool: AgentTool, call: ToolCall) {
            // a fixed short phrase before the first tool (no tokens); tool blocks never reach TTS.
            if (voiceOut != null && toolCues++ == 0) voiceCue?.invoke(VoiceCues.before(tool.name, 0))
        }
    }
    // process_file: one fresh prompt per part (no history, no thinking), output up to
    // half the window; the part itself about 55% of that (translations grow).
    val chunkMax = (ctxTokens / 2).coerceIn(512, 4096)
    val chunkIn = minOf((chunkMax * 0.55).toInt(), ctxTokens - chunkMax - 400).coerceAtLeast(200)
    val chunkSampling = c.engine.samplingFor(true).copy(maxNewTokens = chunkMax, contextShift = false)
    val chunkLlm = ChunkLlm { system, user ->
        val sb = StringBuilder()
        val filter = StopTokenFilter()
        var stopped = false
        c.engine.generate(listOf(PromptMessage(PromptMessage.SYSTEM, system), PromptMessage(PromptMessage.USER, user)), chunkSampling, Requester.CHAT, engineOwner).collect { ev ->
            when (ev) {
                is GenEvent.Piece -> {
                    GenerationMonitor.tick()
                    if (stopped) return@collect
                    val clean = filter.push(ev.text)
                    if (filter.stopped) { stopped = true; c.engine.cancel(engineOwner) }
                    if (clean.isNotEmpty()) { timer.onText(clean); sb.append(clean) }
                }
                is GenEvent.Done -> { if (!stopped) sb.append(filter.flush()); lastStats = ev.stats; runStats = runStats.plusPass(ev.stats) }
            }
        }
        sb.toString()
    }
    agentRunning = true
    SystemStatus.update { it.copy(agentRunning = true, tool = null, toolGroup = null, stepsDone = 0) }
    var plan: ContextPlan? = null
    /** 3.7.202：从保存的对话重建下一轮智能体提示词时的大致 token 数（不含本轮运行中的 transcript）。 */
    var freshPromptTokens = 0
    try {
        awaitingEngine = false
        freezeMemory(agentMode = true, ready = ready)
        prepareTurnMemory(agentMode = true, ready = ready)
        val folded = compactIfNeeded(agentMode = true, ready = ready, maxNew = maxNew, manual = false)
        if (folded > 0) notice.value = ContextText.compactNotice(folded)
        val p = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planFor(conversation.value, ready, voice = false, agent = true, maxNewOverride = maxNew) }
        plan = p
        // card chat in 智能体 mode also gets the world book + post-history instructions on the newest
        // user turn (not saved to history; same lore budget as normal chat).
        val history0 = cardTurn(conversation.value, p.messages).filter { it.role != PromptMessage.SYSTEM }
        // 3.6.5: list the user's current-turn attachments (and MCP placeholder syntax) on the newest user turn.
        val lastUserMsg = conversation.value.messages.lastOrNull { it.role == Role.USER }
        val userAttachments = lastUserMsg?.attachments.orEmpty()
        val userTextNow = lastUserMsg?.content.orEmpty().trim()
        // 3.7.104: `/goal` 长期任务（用户要求可多轮、不得随意结束）→ 自动续轮，直到模型明确 [GOAL_DONE]。
        val goalMode = com.iris.localai.agent.core.GoalIntent.isGoal(userTextNow)
        // 3.7.133：持续模式（设置开关或 /持续 命令）自动多轮推进到真正完成；普通模式也已不限制工具调用次数。
        val continuousMode = goalMode || com.iris.localai.agent.core.GoalIntent.isContinuousCommand(userTextNow) || ag.continuousMode
        // 3.7.18：只是让写/改提示词（特别是视频提示词）时，本轮直接隐藏 generate_image 工具，避免模型反复纠结要不要生图。
        if (com.iris.localai.agent.core.PromptIntent.isPromptWriting(userTextNow)) {
            tools = tools.filterNot { it.name == GenerateImageTool.name || it.name == com.iris.localai.agent.tools.GenerateVideoTool.name }
        }
        // 3.7.59：问「你能干嘛 / 有什么功能」时直接用文字介绍，本轮禁用全部工具（避免乱调 image_search 回「请上传图片」）。
        val capabilityQuestion = com.iris.localai.agent.core.PromptIntent.isCapabilityQuestion(userTextNow)
        val auditNow = BatchPlanner.isAuditRequest(userTextNow)
        val progressQuestion = BatchPlanner.isProgressQuestion(userTextNow) && !auditNow
        val toolsForCapability = tools
        if (capabilityQuestion || progressQuestion) tools = emptyList()
        else if (auditNow) tools = tools.filter { it.name in setOf("list", "list_dir", "read", "read_file", "search_files", "search_local", "recall", "browser", "read_image", "process_file") }
        // 3.7.59：用户已经发了网址/链接时，直接用 browser 打开这个网址（不再先拿去 web_search）。
        val directUrl = directUrlFor(conversation.value.messages, userTextNow)
        if (directUrl != null && !explicitSearchWanted(userTextNow)) {
            val hasBrowser = tools.any { it.name == "browser" }
            val hasWeb = tools.any { it.name == "web" }
            if (hasBrowser || hasWeb) tools = tools.filterNot { it.name == "web_search" || (hasBrowser && it.name == "web") }
        }
        val selectedSkillNames = lastUserMsg?.refs.orEmpty().filter { it.kind == TurnRefKind.SKILL }.map { it.name }
        val visionModel = ready?.details?.supportsVision == true
        // 3.7.218：按本轮意图只保留真正可能用到的工具。agentSystemFor/AgentPrompt.build 完全按 tools 生成：
        // 去掉生图/生视频/文件/浏览器/MCP 等无关工具的长规则和参数说明，普通对话和识图不必先预填充 ~10k token。
        // 持续模式、只读审计、@ 指定工具/技能、带文件附件都保留完整工具，避免影响长任务。
        if (only == null && !continuousMode && !auditNow && tools.isNotEmpty()) {
            val refTools = lastUserMsg?.refs.orEmpty().filter { it.kind == TurnRefKind.TOOL }.map { it.name }.toSet()
            val keep = TurnAgent.relevantNames(
                all = tools.map { it.name },
                userText = userTextNow,
                hasImage = userAttachments.any { it.kind == AttachmentKind.IMAGE },
                hasFileAttachment = userAttachments.any { it.kind != AttachmentKind.IMAGE },
                hasAttachment = userAttachments.isNotEmpty(),
                explicitSkill = selectedSkillNames.isNotEmpty(),
                forced = refTools + if (directUrl != null) setOf("browser") else emptySet(),
                vision = visionModel,
                imageRequest = imgRequestNow,
                videoRequest = videoRequestNow,
            )
            tools = tools.filter { it.name in keep }
        }
        val directUrlNote = if (directUrl != null) "\n\n<direct_url>\n用户已经给了网址：$directUrl\n涉及这个链接时不要把它当搜索关键词，不要调用 web_search 或搜索引擎；第一步直接 browser(action=\"open\", url=\"$directUrl\") 打开它（没有 browser 再用 web(url=\"$directUrl\")）。打开后先 browser(action=\"read\") 看真实页面；要下载 APK 就继续点 Releases / 最新版本 / .apk 链接再用 browser(action=\"download\", url=…)；如果打开的是搜索结果页，第一条明显是目标链接就立刻 browser(action=\"click\", id=编号) 点进去，绝不能只看搜索摘要就回答。\n</direct_url>" else ""
        // 3.7.6: 用户发了图片并在问出处/什么动漫/谁画的 → 第一步强制先走 image_search（不让 MCP/联网搜索抢跑）
        val capabilityNote = if (capabilityQuestion) capabilityBlock(toolsForCapability, visionModel) else ""
        // 3.7.48: 浏览器截图只给真正能看图的模型——本地视觉模型（挂了 mmproj）直接可以；
        // 外部模型要支持图片（或之前成功带图请求过），否则文字模型会被服务端 400（NO_VISION）。
        val remoteKey = ready?.model?.fileName
        val browserVision = visionModel && tools.any { it.name == "browser" } &&
            (remoteKey == null || !com.iris.localai.engine.remote.RemoteIds.isRemote(remoteKey) ||
                com.iris.localai.engine.remote.RemoteVision.ok(getApplication(), remoteKey))
        val imageTextOnly = userAttachments.any { it.kind == AttachmentKind.IMAGE } && ImageSearchTool.looksLikeTextTask(userTextNow)
        // 3.7.141：生图/改图请求绝不能先走「识图出处」。用户写「电影海报 / 图中人物 / 角色」时会误命中出处关键词，
        // 先跑 360 识图不但多等很久，还会把参考图错认成别的角色（Bocchi 被认成 Another 的黑长直），模型再按错角色写生图提示词。
        val imageOriginFirst = !imgRequestNow && !videoRequestNow &&
            userAttachments.any { it.kind == AttachmentKind.IMAGE } &&
            !imageTextOnly && tools.any { it.name == ImageSearchTool.name } && ImageSearchTool.looksLikeOriginQuestion(userTextNow)
        val ocrDirectNote = if (!imageTextOnly) "" else if (visionModel) {
            "\n\n<must_ocr_direct>\n用户发图只是让你识别/提取/翻译图片上的文字，不是查图片出处。即使只说「翻译一下」「翻一下」「提取下文字」也要当作读图 OCR：先提取图片里的原始文字，再按用户要求翻译或回答。当前模型能直接看见图片，禁止调用 image_search、firecrawl_scrape、firecrawl_search、web_search 或任何搜索/抓取工具。\n</must_ocr_direct>"
        } else {
            "\n\n<must_ocr_direct>\n用户发图只是让你识别/提取/翻译图片上的文字，不是查图片出处。当前是纯文本模型，不能直接看见图片：App 已用内置「图片理解」把图片内容转写在本轮消息的 <image_understanding> 里。请直接依据其中的图中文字完成识别/提取/翻译；若转写不完整，可调用 read_image(prompt=\"提取并完整转写图中文字\") 重新识别。禁止调用 image_search、firecrawl_scrape、firecrawl_search、web_search 或任何搜索/抓取工具。\n</must_ocr_direct>"
        }
        // 3.7.144：续做/问进度时用户往往只发「继续吧」。先找回上一轮真正的用户任务和最近一次进度说明，
        // 否则拆批规划器只能看到「继续吧」，会输出「明确目标/梳理结构/核心内容/最终验证」这类通用模板。
        val priorMessagesNow = conversation.value.messages.let { list ->
            val idx = list.indexOfLast { it.id == lastUserMsg?.id }
            if (idx >= 0) list.subList(0, idx) else if (list.isNotEmpty()) list.dropLast(1) else list
        }
        val shortContinueNow = BatchPlanner.isShortContinue(userTextNow)
        val recoveredTaskNow = if (!shortContinueNow) "" else {
            val priorUser = priorMessagesNow.takeLast(40).filter { it.role == Role.USER && !BatchPlanner.isShortContinue(it.content) }
            (priorUser.lastOrNull { it.content.trim().length >= 24 } ?: priorUser.lastOrNull { it.content.trim().length >= 8 })
                ?.content?.trim()?.take(2500).orEmpty()
        }
        val lastAssistantReportNow = priorMessagesNow.lastOrNull { m ->
            // 3.7.150：跳过 App 生成的进度直答，找最近一次真正的批次汇报，避免进度回复互相套娃/缺“还剩什么”。
            m.role == Role.ASSISTANT && m.content.isNotBlank() &&
                !BatchPlanner.isProgressAnswer(ThinkParser.parse(m.content, expectThinking = false).answer)
        }?.let { ThinkParser.parse(it.content, expectThinking = false).answer.trim() }?.takeLast(1000).orEmpty()
        // 3.7.147：用户只问「还差多少/进度/做完了吗」时，直接用已有计划和上一轮汇报回答，不调用任何工具、不读整份 HTML。
        val progressQuestionNow = BatchPlanner.isProgressQuestion(userTextNow) && !BatchPlanner.isAuditRequest(userTextNow)
        val progressOutcomeNow: AgentOutcome? = if (progressQuestionNow)
            buildProgressOutcome(c, convId, userTextNow, lastAssistantReportNow) else null
        // 3.7.135：内置技能「分批次开发」→ 网页/3D 任务强制新建干净目标文件并走分阶段进度条；
        // 3.7.136：持续模式自动启用同一套任务拆解/分批执行，像 GPT 持续执行那样先分析再分批推进。
        val explicitBatchSkill = WebBuild.isBatchSkillSelected(selectedSkillNames)
        val taskForComplexity = if (BatchPlanner.isResumeCommand(userTextNow) && recoveredTaskNow.isNotBlank()) recoveredTaskNow else userTextNow
        // 3.7.183：彻底移除持续模式/普通模式的自动分批；只有用户明确在技能里选择「分批次开发」才走 BatchPlanner。
        val batchWanted = !progressQuestion && !auditNow && explicitBatchSkill
        // 用户用 @ 指定技能时把技能正文直接放进本轮提示（小模型调 skill 工具常漏参数；这样即使不调用也能照做）。
        val selectedSkillBodies = if (selectedSkillNames.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
            selectedSkillNames.map { n ->
                n to runCatching {
                    c.agent.skills.find(n)?.let { com.iris.localai.agent.tools.SkillCatalog.frontMatter(it.body()).second.trim().take(3000) }
                }.getOrNull()
            }
        }
        val skillBlock = if (selectedSkillBodies.isEmpty()) "" else buildString {
            append("\n\n<selected_skills>\n用户为本条消息指定了下面的技能，内容已加载，直接照做（不必再调用 skill 工具）：\n")
            for ((n, body) in selectedSkillBodies) {
                if (body != null) {
                    append("### ").append(n).append("\n").append(body).append("\n")
                } else {
                    append("### ").append(n).append("（没找到这个技能，用 skill 工具查可用技能）\n")
                }
            }
            append("</selected_skills>")
        }
        // 3.7.48: 带视觉的模型 + 内置浏览器——告诉它截图怎么看、坐标怎么点、别编造成功。3.7.49: 评论区（Shadow DOM）会出现在 read 里，截图放大+坐标网格。
        val visionBrowserBlock = if (browserVision) "\n\n<vision_browser>\n当前模型能直接看见图片；内置浏览器（browser 工具）在 open/click/type/scroll/back 后自动附上最新页面截图；read 只返回文字快照（省图片预填充，更快），需要看画面时再调用 browser(action=\"shot\")；执行 read 后没有新截图时不要误以为操作失败（红圈 = 你上一次点击的位置；淡青网格线标了 250/500/750 坐标刻度）。\n- 先看截图再下结论：截图 + 页面标题/URL 才是真实状态。说「已打开视频页 / 已点赞 / 已评论」之前，截图里必须真的有对应变化；截图没变就是刚才没点中。禁止编造成功，禁止说「模拟的操作结果」。\n- 点图片、视频封面、图标、卡片、任意位置：browser(action=click, x=…, y=…)，x,y 是 0-1000 相对坐标（可借网格线估位置；左上 (0,0)，右下 (1000,1000)，正中间 (500,500)）。\n- 点按钮/文字/输入框前先 browser(action=read)：快照会列出当前可点的元素编号（包括动态加载的评论框 input:rich；评论区没出现就先 scroll down 再 read）。快照里带「←评论框」标记的是评论框（placeholder 常是「天青色等烟雨，评论区在等你」）；带「←弹幕框，不是评论」的是视频顶部的弹幕输入框；按钮后面标「（发弹幕，不是评论）」的是发弹幕的「发送」，绝对不要点。点击用 click(id=…)，快照里没看到目标再用 click(text=文字)。\n- B站页面顶部右上角的粉色「投稿」按钮是上传视频，绝对不要点（点了会进 member.bilibili.com 创作中心投稿页）；出现 member.bilibili.com 不是登录页，不要让用户扫码，误进就立刻 browser(action=back) 或 open https://www.bilibili.com/ 回首页。搜索 UP 主/视频用顶部搜索框 input:search；不要点会员购/下载客户端/游戏中心/直播/创作中心。\n- 评论内容绝不能擅自改写：用户说「评论三个狗头」= 发一条评论，内容为 [doge][doge][doge]（三个狗头表情 = 三个 [doge] 连写；不要改成「哈哈/笑哭」，也不要分三条评论）；用户让评论什么就原样输入什么（保留原文和数量），发布后核对评论列表里的内容一致才算完成。\n- 写评论的固定顺序（B站新版评论区回车不提交，一定要点「发布」；页面窄的时候「发布」按钮可能要先往下滑评论区才出现）：① read 找带「←评论框」标记的 input:rich / textarea，记下纯数字编号（id 写 44，不要写 [44]）→ ② 一步调用 browser(action=type, id=评论框编号, text=评论内容, submit=true)：工具会自动在评论区找「发布」按钮并点击，找不到会自动往下滚一屏再找、再按 Ctrl+Enter/回车，结果末尾的 [提交结果] 会写明是否点到、输入框是否已清空 → ③ 看返回的最新截图和 [提交结果]：如果输入框里文字还在、评论列表里没有你的评论，就是还没发出去——B站评论框回车不提交，不要只按回车；最稳是 browser(action=scroll, direction=down) 后 read，找标着「←发布按钮」的 button 用 click(id=编号) 点它（或 click(text=发布)，或按截图找蓝色「发布」按钮 click(x=…, y=…)）；再不行先 click 评论框再 type 一次（会自动聚焦并点发布）；多试几次直到输入框清空且评论出现在列表里 → ④ 只有截图/快照里真的看到你的评论才能说「已评论」；没看到就如实说卡在哪一步，绝不能编造成功。严禁点击页面顶部弹幕栏的「发送」按钮——那是发弹幕，不是评论。" else ""
        // 3.7.100：明确要生图且本轮有 generate_image 工具时，再给模型一条强提示，避免只把英文提示词当正文输出。
        val imageDirectNote = if (refineImageNow && tools.any { it.name == GenerateImageTool.name })
            "\n\n<must_generate_image>\n用户这句话是在接着上一轮生成的图片提修改/重做要求（例如换风格、改细节、重新生成）。第一步必须调用 generate_image 重新出图，结合上一轮的图片内容和这次改动写完整 prompt；如果上一轮结果里有 images/… 路径且这次是改图/重绘，把它作为 image 传入；不要只给提示词，也不要说工具不可用。\n</must_generate_image>" else if (imgRequestNow && tools.any { it.name == GenerateImageTool.name })
            "\n\n<must_generate_image>\n用户这条消息明确要求直接生成图片，不是让你写提示词。第一步必须调用 generate_image(prompt=\"...\"" +
                (if (userAttachments.any { it.kind == com.iris.localai.data.AttachmentKind.IMAGE }) ", image=\"@attachment_path:1\"" else "") +
                ") 生图，不要只输出英文提示词或 JSON 数组。" +
                (if (userAttachments.any { it.kind == com.iris.localai.data.AttachmentKind.IMAGE }) "本轮带了图片，修改/重绘/以图生图必须把它当底图传入，不能从零文生图。" else "") +
                "\n如果本轮带参考图/附件图（image=\"@attachment_path:1\"），提示词里必须明确保持参考图原有画风：参考图是二次元动漫/插画就写「严格保持二次元动漫画风、2D平涂赛璐璐、线条清楚，不要真人化、不要写实、不要3D渲染」，绝不能让本地生图模型把二次元洗成真人/3D。" +
                "\n更重要的是必须保持参考图里同一个角色的身份与造型：发色、发型、瞳色、发饰、服装、配饰（眼罩/耳机/吉他/领结等）全部照参考图写，绝不能换成另一个角色，也不要自己改成泛化的黑长直校服少女；只按用户要求改构图、背景、光线和文字。不要调用 image_search/识图出处。\n</must_generate_image>" else ""
        // 3.7.123：用户明确要生成视频时，强提示模型直接调用 generate_video，而不是回答「我无法生成视频」或只给提示词。
        val videoDirectNote = if (refineVideoNow && tools.any { it.name == com.iris.localai.agent.tools.GenerateVideoTool.name })
            "\n\n<must_generate_video>\n用户这句话是在接着上一轮生成的视频提修改/重做要求（例如「画质高点，动漫风格的」「换成黑猫」「再长一点」）。第一步必须调用 generate_video 重新生成修改后的 MP4：以上一轮视频的主体、场景和提示词为基础，完整落实用户这次说的风格/画质/主体/时长等改动，写成新的完整视频描述 prompt；用户明确说了秒数就填对应 duration（两档：≤5 秒约 4.5 秒、>5 秒约 6.6 秒），没说明就沿用上一轮时长。绝不能说工具不可用、不能只给提示词或建议用户重新挂工具。\n</must_generate_video>" else if (videoRequestNow && tools.any { it.name == com.iris.localai.agent.tools.GenerateVideoTool.name })
            "\n\n<must_generate_video>\n用户这条消息明确要求直接生成视频（例如「生成一段 3 秒的…视频」），不是让你写提示词/关键词，也绝不能回答「我无法生成视频」。第一步必须直接调用 generate_video(prompt=\"完整的视频画面描述（主体+动作+场景+镜头+光线风格）\", duration=3) 真正生成 MP4；用户说几秒就填 duration=几秒（默认 3）。App 会自动短暂卸载聊天模型、用本机 AI 视频模型生成并保存到工作区 videos/，完成后切回聊天模型。\n</must_generate_video>" else if (videoRequestNow)
            "\n\n<must_generate_video>\n用户这条消息明确要求直接生成视频，但当前没有可用的本机视频模型（或未启用 generate_video 工具）。请如实告诉用户：请先到侧栏「AI 视频」下载 MiniMax-H3 pi-H3 1.5 Q4（带声音，MobiInfer 官方视频管线），下载完成后在聊天里直接说「生成…视频」即可生成；不要回答「我无法生成视频」，也不要只给关键词。\n</must_generate_video>" else ""
        // 3.7.184：彻底移除默认自动分批/自动阶段计划。未选择「分批次开发」技能时，网页/3D 制作和修复都按普通智能体任务直接执行；
        // 只有明确选择「分批次开发」技能时才走 BatchPlanner，由模型按复杂度决定批数。
        val webToolNames = tools.map { it.name }.toSet()
        // 分批技能下的网页新建任务：沿用唯一目标文件规则，并把目标写进批次提示，避免覆盖工作区旧 HTML。
        val batchWebSpec = if (batchWanted && !auditNow && tools.isNotEmpty())
            WebBuild.detect(userTextNow, c.agent.sandbox.root, webToolNames, forceNew = true) else null
        // 默认路径只用来识别目标文件并生成非阶段的网页制作提示，不创建任何自动计划或阶段进度。
        // 3.7.193：用户说「继续/在原有文件上继续做」时，优先绑定工作区里真实存在的 HTML，
        // 不沿用第一句「全新任务」生成的 index-2.html 目标，避免模型对着不存在的目标只读不写。
        val recentHistoryText = history0.takeLast(10).joinToString("\n") { it.content.take(1200) }
        val continueSpec = if (auditNow || tools.isEmpty() || batchWanted) null else
            WebBuild.continueSpec(userTextNow, recentHistoryText, c.agent.sandbox.root, webToolNames)
        val webSpec = continueSpec ?: if (auditNow || tools.isEmpty() || batchWanted) null else
            WebBuild.detect(userTextNow, c.agent.sandbox.root, webToolNames, forceNew = false)
        // 3.7.184：默认不再走 WebBuild 3 阶段/2 阶段或修复 4 阶段自动编排；这些分支保留给历史代码但运行时恒为 null。
        val webBuild: WebBuild.Spec? = null
        activeSingleShotTarget = webBuild?.takeIf { it.singleShot }?.target
        activeWebTarget = webSpec?.target ?: webBuild?.target
        // 3.7.127：修复已有 HTML → 4 阶段进度条（定位报错 / 修改原文件 / 验证页面 / 收尾）。
        // 短回复「继续 / 修复吧 / 接着修」继承上文最近提到的已有 html，避免只说「继续」时看不到进度条。
        val fixRootNow = c.agent.sandbox.root
        val fixInput = run {
            val shortContinue = userTextNow.length <= 28 && !userTextNow.contains(".htm", true) &&
                Regex("(?i)(修复|修|改|继续|接着|再试|重试|开始|弄|搞|补|试试|来吧)").containsMatchIn(userTextNow)
            if (!shortContinue) userTextNow else {
                val prevHtml = conversation.value.messages
                    .filter { it.role == Role.USER && it.content.trim() != userTextNow }
                    .takeLast(12)
                    .lastOrNull { m ->
                        Regex("(?i)([\\w./-]+\\.html?)").findAll(m.content).any { r ->
                            val n = r.groupValues[1].trimStart('.', '/')
                            java.io.File(fixRootNow, n).isFile
                        }
                    }
                if (prevHtml != null) prevHtml.content + "\n" + userTextNow else userTextNow
            }
        }
        val fixSpec = if (batchWanted || goalMode || auditNow || webSpec != null || tools.isEmpty()) null else
            WebBuild.detectFix(fixInput, fixRootNow, tools.map { it.name }.toSet())
        val fixBuild: WebBuild.Spec? = null
        // 3.7.184：只有显式选择「分批次开发」技能才进入 BatchPlanner（包括网页/3D 制作和网页修复）；
        // 普通/持续模式不再自动分批、不再自动套 3 阶段或 4 阶段计划。
        val useBatchRunner = batchWanted
        // 3.7.137：分批执行时进度完全由 App 的 BatchPlanner 维护，移除 plan 工具防止模型调用 plan
        // 把 App 拆好的批次覆盖成一条（或把 steps 写成字符串变成 0/1 进度）。
        if (useBatchRunner) tools = tools.filterNot { it.name == com.iris.localai.agent.tools.PlanTool.name }
        // 3.7.141：明确生图/改图时移除识图出处工具，避免小模型先 360 识图再被错误识别结果带偏。
        if (imgRequestNow || videoRequestNow) tools = tools.filterNot { it.name == ImageSearchTool.name }
        // 持续模式：要求模型不要在取得成果前停下写总结；web 阶段式制作 / 分批执行由 App 自己推进，不叠加 [GOAL_DONE] 约束。
        // 3.7.139：明确生图/生视频是单次工具任务，完成后直接收尾，不走 [GOAL_DONE] 续轮（否则小模型会在出图后再来几轮“好的，我将…”并重复生图）。
        val directMediaTask = imgRequestNow || videoRequestNow
        val goalExtraDeliverableRule = if (DeliverableIntent.hasExtraDeliverables(userTextNow))
            "本次任务明确要求完整项目结构、README/task.md 或最终作品名 HTML：允许并且必须创建 task.md、README.md 等说明/项目文件，并在主页面完成并验证后另存唯一一个以作品名命名的独立 HTML 成品副本；主页面必须保留，不能用副本替代主文件；除该最终副本外不要另建其它骨架/备份/变体 HTML。"
        else "不要另建第二个 HTML 或换新文件名来替代当前目标。"
        val goalBlock = if (continuousMode && webBuild == null && !useBatchRunner && !directMediaTask && !progressQuestion && !auditNow)
            "\n\n<goal_mode>\n注意：任务文本里的「全新任务 / 不能查记忆 / 不能用已有的文件」只表示不要复用无关旧作品，绝不禁止继续修改你自己在本任务中创建的文件；用户说「继续」时直接在现有文件上 edit 补全，$goalExtraDeliverableRule\n你正在执行持续模式/长期任务：可以并且必须执行多轮，直到 task.md / 用户要求全部完成并实际验证。每轮只做一个工具调用；不要在中途写总结、状态汇报或结束语，也不要问用户要不要继续。只有全部要求都完成、并经过实际运行/截图/检查验证后，才输出最终交付，并在最后一行单独写 [GOAL_DONE]。未完成前禁止输出 [GOAL_DONE]。\n</goal_mode>"
        else ""
        if (webBuild != null) {
            c.agent.plans.put(convId, WebBuild.plan(webBuild, 0))
            // 进度计划由 App 维护，避免模型调用 plan 覆盖掉阶段；3.7.167：网页生成/修复期间移除 tidy/delete_file，
            // 防止模型用删除旧 HTML 绕过写入限制（一次成稿目标由 webWriteTarget 放行）。
            tools = tools.filterNot { it.name == com.iris.localai.agent.tools.PlanTool.name || it.name == "tidy" || it.name == "delete_file" }
        } else if (fixBuild != null) {
            c.agent.plans.put(convId, WebBuild.plan(fixBuild, 0))
            tools = tools.filterNot { it.name == com.iris.localai.agent.tools.PlanTool.name || it.name == "tidy" || it.name == "delete_file" }
            fixProgressHook = { st ->
                val ok = st.filter { it.status == StepStatus.OK && it.tool != "格式错误" }
                var stage = 0
                // 第1步：拿到报错/读过代码
                if (ok.any { it.tool in setOf("browser", "read", "read_file", "list", "web", "web_fetch", "web_search") }) stage = 1
                // 3.7.129：browser 调用「成功」只代表成功读到了页面，不代表页面没报错！页面仍有
                // [页面脚本错误] / Unexpected token / 网页无法打开 时不算验证通过（之前任何 ok 的 browser
                // 都让「验证页面」变绿，导致页面还是红屏错误进度条却已 3/4「收尾汇报」）。
                fun browserClean(x: AgentStep): Boolean {
                    if (x.status != StepStatus.OK || x.tool != "browser") return false
                    val body = x.detail.ifBlank { x.result }
                    if (body.contains("[页面脚本错误]") || body.contains("页面脚本错误") || body.contains("[脚本错误]")) return false
                    if (body.contains("网页无法打开")) return false
                    if (body.contains("(empty page)")) {
                        // 3.7.242：文字快照为空但截图画面信息已证明真实画布渲染出帧，不算验证失败。
                        val rendered = Regex("真实画布显示[\\s\\S]{0,80}已渲染\\s*[1-9]\\d*\\s*帧").containsMatchIn(body) ||
                            Regex("已渲染\\s*[1-9]\\d*\\s*帧").containsMatchIn(body)
                        if (!rendered) return false
                    }
                    return true
                }
                // 第2步：edit 成功改过原文件
                val lastEdit = st.indexOfLast { it.status == StepStatus.OK && it.tool in setOf("edit", "edit_file") }
                if (lastEdit >= 0) {
                    stage = maxOf(stage, 2)
                    // 第3步：最后一次 edit 之后的最近一次 browser 必须真的没有页面脚本错误，才算验证通过；
                    // 若验证通过后模型又 edit 把页面改坏，会退回 2/4，不再停留在假绿。
                    val lastBrowser = st.subList(lastEdit + 1, st.size).lastOrNull { it.tool == "browser" }
                    if (lastBrowser != null && browserClean(lastBrowser)) stage = maxOf(stage, 3)
                }
                // 3.7.131：正在流式生成/执行的 edit（含「正在写入」临时卡）属于第 2 阶段「修改原文件」。
                // 之前只按已完成的 edit 算 stage=2，于是模型边写下一段 edit、计划卡却写着「当前制作：验证页面」，自相矛盾。
                val runningEdit = st.lastOrNull {
                    (it.status == StepStatus.RUNNING || it.status == StepStatus.ASKING) &&
                        it.tool in setOf("edit", "edit_file")
                }
                if (runningEdit != null) stage = minOf(stage, 1)
                fixStageNow = stage
                c.agent.plans.put(convId, WebBuild.plan(fixBuild, stage))
            }
        }
        val webBuildNote = (webSpec?.let { WebBuild.directNote(it) } ?: fixSpec?.let { WebBuild.fixNote(it) }).orEmpty()
        // 3.7.136：App 已经接管拆批与进度（BatchPlanner），模型只需要专注当前批次；
        // 若以后有其他非网页场景显式选技能但不走 BatchRunner，仍保留按 plan 推进的提示。
        val batchNote = if (batchWanted && webBuild == null && fixBuild == null)
            if (useBatchRunner)
                "\n\n<batch_skill>\n已开启「分批次开发」技能：App 会先让规划模型按任务复杂度决定批数（简单任务允许 1 批一次写完，复杂任务可拆多批，最多 40 批），写入进度卡片后逐批把「【分批次执行 · 第 N/M 批：…】」提示交给你。" +
                    "每批只完成当前批次，完成并验证后用 1–3 句话汇报本批结果；进度由 App 自动推进，不要调用 plan 工具，不要输出 [GOAL_DONE]，不要一次做完全部批次，也不要问用户要不要继续。" +
                    "网页/3D 任务同样按「分批次执行」提示逐批写；由规划模型按任务复杂度决定批数（简单页面 1 批一次写完），不要再套固定 3 阶段计划。\n</batch_skill>"
            else
                "\n\n<batch_skill>\n用户已开启「分批次开发」技能。开始前先调用 plan(action=\"set\", title=\"分批次开发\", steps=[...]) 拆分批次并逐批执行，每批完成并验证后用 plan(action=\"done\", step=N) 推进进度；不要问用户要不要继续。\n</batch_skill>"
        else ""
        val auditBlock = if (auditNow)
            "\n\n<audit_mode>\n用户要求你实际检查整个项目目前做到哪了，不是只复述计划进度。严格按下面做：\n" +
            "1. 先 list 工作区全部文件，找出主要 HTML/JS/CSS；\n" +
            "2. 对每个主要文件完整读取：用 read(path=\"文件名\", offset=1, limit=200)，之后 offset 依次 +200 继续读，直到读到文件末尾（本轮用户明确要求完整检查，读取上限已放宽，不会拦截）；禁止只读 30 行就猜；\n" +
            "3. 不要调用 edit / write / tidy 或任何修改工具，本轮只读检查；工具列表里没有编辑工具是正常的，不要找编辑工具，也不要因此停下或反复纠结；\n" +
            "4. 对照原任务和批次计划，在最终回答里明确列出：「已完成哪些内容」「还没做哪些内容」「还差大约百分之几」「每个工作区文件当前行数/状态」「建议下一批接着做什么」。不要只输出「计划 0/4 批已完成」；\n" +
            "5. 本轮不受持续模式/长期任务约束：检查并汇报完就直接结束，不要输出 [GOAL_DONE]，不要继续执行或修改文件。\n</audit_mode>" else ""
        val thinkLangNote = if (I18n.uiLang().startsWith("zh")) "\n\n【思考语言】<think> 推理必须用简体中文，不要用英文整段思考；代码、路径、工具名和英文报错可保留原文。" else ""
        val attachBlock = com.iris.localai.util.io.Attachments.agentBlock(
            userAttachments, com.iris.localai.agent.mcp.McpAttachHints.build(tools),
        ) + skillBlock + GenuiNative.turnBlock(userTextNow) + webBuildNote + batchNote + auditBlock + (if (imageOriginFirst) "\n\n<must_use_image_search>\n用户发了图片并问的是图片本身（出处 / 动漫 / 电影 / 电视剧 / 综艺 / 明星 / 演员 / 歌手 / 人物 / 画师 / 画手 / 插画师 / 作者 / 同款 / 地点 / 商品等任何类型）：第一步直接调用 image_search()（无参数，App 会自动按问题选图库：电影/明星/演员/人物/真人优先 360/百度通用识图，动漫/插画/画师才先查 SauceNAO / trace.moe / ascii2d / IQDB）。第一步只输出 image_search() 调用，不要先写答案/猜测；在 image_search 返回之前禁止调用 firecrawl_scrape、firecrawl_search、web_search、skill、浏览器或任何其他工具，等结果返回后再回答。\n</must_use_image_search>" else "") + ocrDirectNote + visionBrowserBlock + lookupNudge(userTextNow, tools) + capabilityNote + directUrlNote + imageDirectNote + videoDirectNote + goalBlock + thinkLangNote
        val history = if (attachBlock.isEmpty()) history0 else history0.toMutableList().also { h ->
            val i = h.indexOfLast { it.role == PromptMessage.USER && !it.content.startsWith("<tool_response>") }
            if (i >= 0) h[i] = h[i].copy(content = h[i].content + attachBlock)
        }
        // stable system prompt (persona + tools + instructions + frozen memory); the plan goes on the new user turn.
        val base = listOf(PromptMessage(PromptMessage.SYSTEM, agentSystemFor(conversation.value, ready, tools))) +
            AgentPrompt.withPlanNote(history, if (webBuild != null || fixBuild != null) null else c.agent.plans.get(convId))
                .let { if (voiceOut != null) VoiceStyle.withVoiceSystem(it) else it }
        val budget = (ctxTokens - maxNew - 32).coerceAtLeast(ctxTokens / 3)
        // continue from the previous 智能体 run's full prompt when nothing in between
        // changed, so the engine reuses its KV cache (fast first token) and the model still sees
        // the earlier tool calls and results.
        val runBase0 = continuedAgentBase(convId, reply.id, base, folded, budget) ?: base
        // 3.7.1：任务开头给工作区文件名清单（接着上一轮跑时只报变化）
        val wsNote = if (tools.any { it.name == com.iris.localai.agent.tools.ListTool.name || it.name == com.iris.localai.agent.tools.ReadTool.name })
            runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.iris.localai.agent.core.WorkspaceNotes.noteFor(convId, com.iris.localai.agent.core.WorkspaceNotes.snapshot(c.agent.sandbox), continued = runBase0 !== base)
            } }.getOrNull() else null
        // 3.7.1 第二包：完整清单放系统提示末尾（标明仅供参考），变化单独一段；不再挂在用户消息上
        val runBase = com.iris.localai.agent.core.WorkspaceNotes.apply(runBase0, wsNote)
        freshPromptTokens = base.sumOf { com.iris.localai.util.TokenEstimator.message(it.content) } +
            com.iris.localai.util.TokenEstimator.estimate(wsNote.orEmpty())
        android.util.Log.i("IrisAgent", "base: ${if (runBase0 === base) "rebuilt" else "continued"} msgs=${runBase.size} prompt~${runBase.sumOf { com.iris.localai.util.TokenEstimator.message(it.content) }}tok")
        fun buildLoop(goalModeOn: Boolean, fixTaskOn: Boolean, activeTools: List<AgentTool> = tools) = AgentLoop(
            model = model, tools = activeTools,
            permissionOf = { t -> c.agent.settings.current.permission(t) },
            env = c.agent.env(convId, setOfNotNull(conversation.value.messages.lastOrNull { it.role == Role.USER }?.id, reply.id),
                // 3.7.98 性能：本地 MobiInfer 的每次工具结果都会重新 prefill，快照预算收紧到 1400 tokens（约少 30% 预填充）。
            llm = chunkLlm, chunkTokens = chunkIn, enabledTools = activeTools,
            outputTokens = AgentOutput.toolTokens(ctxTokens),
                attachments = userAttachments, selectedSkills = selectedSkillNames, vision = browserVision, userText = userTextNow,
                webWriteTarget = webBuild?.target ?: webSpec?.target),
            // 3.7.133：普通模式 / 修复网页 / 持续模式都不再限制工具调用次数（原固定 8/10/24/60 步上限会
            // 让修复任务在还没改完时就被迫停下）；循环和无解由 AgentLoop 的重复调用/连续失败检测负责收尾。
            callbacks = callbacks, maxSteps = Int.MAX_VALUE,
            contextBudget = budget,
            answerOf = { ThinkParser.parse(it, expectThinking = prefix.isNotEmpty()).answer },
            // 可取消：停止生成时中断工具线程（浏览器等待、网络读取会立即抛出），不再空等到 sleep 结束。
            runTool = { block -> kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { block() } },
            // 补充 typed during the run reach the model before its next step.
            pendingNotes = { takeAgentNotes(convId) },
            requiredTools = conversation.value.messages.lastOrNull { it.role == Role.USER }?.refs.orEmpty()
                .filter { it.kind == TurnRefKind.TOOL }.map { it.name } + if (imageOriginFirst) listOf(ImageSearchTool.name) else emptyList(),
            userTask = userTextNow,
            imageSearchFirst = imageOriginFirst,
            ocrDirect = imageTextOnly,
            goalMode = goalModeOn,
            fixTask = fixTaskOn,
            readOnlyAudit = auditNow,
        )
        // 3.7.234：只读审计/进度提问轮不能被持续模式的 goalMode 接管；否则工具已裁剪成只读，
        // 模型却仍被要求「继续执行直到完成目标」，会纠结没有 edit/write 并长时间空转。
        val loop = buildLoop(continuousMode && !auditNow && !progressQuestion && webBuild == null && !useBatchRunner && !directMediaTask, fixBuild != null)
        // 新的这一轮开始后，上一轮 transcript 的锚点已经变成旧消息；内存和磁盘副本一起清掉。
        clearAgentTranscript(convId)
        val o: AgentOutcome
        if (progressOutcomeNow != null) {
            // 3.7.147：进度提问直接返回计划/上一轮汇报，不进入任何模型/工具循环。
            o = progressOutcomeNow
        } else if (webBuild == null && useBatchRunner) {
            // 3.7.136：GPT 式持续执行：先分析拆批（PlanCard 立即显示总进度），再逐批在干净上下文里执行。
            val existingPlan = c.agent.plans.get(convId)
            // 3.7.144：工作区扫描提前到规划前，规划器能看到已有 HTML/JS/CSS，只规划还没做完的内容。
            val existingWebFiles = webFileSummary(c)
            val batchWebTargetNote = batchWebSpec?.let { "\n\n目标文件：${it.target}（新建，所有代码只写进这个文件，不要覆盖工作区其它旧 HTML）" }.orEmpty()
            val batchTask = (if (BatchPlanner.isShortContinue(userTextNow) && recoveredTaskNow.isNotBlank())
                recoveredTaskNow + "\n\n用户当前消息：" + userTextNow
            else userTextNow) + batchWebTargetNote
            val planContext = buildString {
                if (lastAssistantReportNow.isNotBlank()) append("最近一次助手进度说明：\n").append(lastAssistantReportNow).append("\n")
                if (existingWebFiles.isNotEmpty()) append("工作区已有文件（不要整页重写，只增量修改）：").append(existingWebFiles.joinToString("、")).append("\n")
                append("用户当前消息：").append(userTextNow)
            }.trim()
            val existingStepTexts = existingPlan?.steps?.map { it.text }.orEmpty()
            // 旧计划如果是「明确目标/梳理结构/…」通用模板，而且现在能找回原任务，就不继续用它，改为按原任务重新规划具体内容批次。
            val genericOldPlan = BatchPlanner.looksGeneric(existingStepTexts)
            val resumePlan = existingPlan != null && !existingPlan.finished && existingStepTexts.isNotEmpty() &&
                BatchPlanner.isResumeCommand(userTextNow) && !(genericOldPlan && recoveredTaskNow.isNotBlank())
            val planSteps: List<String>
            val planTitle: String
            val startAt: Int
            if (resumePlan) {
                val oldSteps = existingStepTexts
                // 3.7.137：修复旧版本模型调用 plan 留下的「1 个步骤 = 整段 JSON 数组字符串」的坏计划：
                // 例如 steps 显示成 ["批次1:...","批次2:..."]，恢复时自动展开成真正多个批次。
                val rawJoined = oldSteps.joinToString("\n")
                val expanded = if (oldSteps.size <= 1 || oldSteps.any { it.trimStart().startsWith("[") && it.contains("批次") })
                    BatchPlanner.parseSteps(rawJoined, BatchPlanner.stepTitleLimit(ctxTokens)) else emptyList()
                planSteps = (if (expanded.size >= 2 && (oldSteps.size < 2 || expanded.size > oldSteps.size)) expanded else oldSteps)
                    .take(BatchPlanner.MAX_STEPS)
                planTitle = existingPlan!!.title.ifBlank { BatchPlanner.title(batchTask) }
                val open = BatchPlanner.firstOpen(existingPlan)
                // 3.7.140：旧计划被展开/截断时不再粗暴从第 1 批重来：已完成批次数能对上就接着下一个未完成批次。
                startAt = when {
                    // 旧版把整段 JSON 数组塞进 1 个步骤：展开后没有任何一批真正做完，从第 1 批开始。
                    oldSteps.size < 2 && expanded.size >= 2 -> 0
                    planSteps == oldSteps.take(BatchPlanner.MAX_STEPS) -> open.coerceIn(0, planSteps.size)
                    else -> minOf(open, planSteps.size)
                }
                c.agent.plans.put(convId, BatchPlanner.plan(planTitle, planSteps, startAt, ctxTokens))
                android.util.Log.i(GEN_TAG, "batch resume: ${startAt + 1}/${planSteps.size} steps=${planSteps}")
            } else {
                act(I18n.s(R.string.b37136_planning))
                // 3.7.144：规划输入必须是原任务 + 最近进度/已有文件，不能只传「继续吧」。
                val planInputTask = (when {
                    BatchPlanner.isShortContinue(userTextNow) && recoveredTaskNow.isNotBlank() -> batchTask
                    BatchPlanner.isShortContinue(userTextNow) && lastAssistantReportNow.isNotBlank() ->
                        "根据下面的进度说明继续完成原任务：\n" + lastAssistantReportNow + "\n用户当前消息：" + userTextNow
                    else -> userTextNow
                }).let { if (batchWebSpec != null && !it.contains("目标文件：")) it + batchWebTargetNote else it }
                val planRaw = runCatching { chunkLlm.complete(BatchPlanner.PLAN_SYSTEM, BatchPlanner.planningPrompt(planInputTask, planContext, ctxTokens)) }.getOrDefault("")
                var parsedPlan = BatchPlanner.parseSteps(planRaw, BatchPlanner.stepTitleLimit(ctxTokens))
                // 3.7.144：只回「继续吧」时模型容易给通用流程模板；检测到就再规划一次，要求落到具体内容块。
                if (BatchPlanner.looksGeneric(parsedPlan) && planInputTask.length >= 24) {
                    val retryRaw = runCatching {
                        chunkLlm.complete(BatchPlanner.PLAN_SYSTEM,
                            BatchPlanner.planningPrompt(planInputTask, planContext, ctxTokens) +
                                "\n\n上一次输出太笼统。禁止「明确目标/梳理结构/执行核心内容/最终验证」这类通用步骤；请按这个任务的具体内容、场景元素或功能模块重新拆分（批数由你按复杂度决定，简单任务一批即可），只输出 JSON 字符串数组：")
                    }.getOrDefault("")
                    val retrySteps = BatchPlanner.parseSteps(retryRaw, BatchPlanner.stepTitleLimit(ctxTokens))
                    if (!BatchPlanner.looksGeneric(retrySteps)) parsedPlan = retrySteps
                    android.util.Log.i(GEN_TAG, "batch plan retry generic=${BatchPlanner.looksGeneric(parsedPlan)} steps=$parsedPlan")
                }
                planSteps = parsedPlan
                planTitle = BatchPlanner.title(if (BatchPlanner.isShortContinue(userTextNow) && recoveredTaskNow.isNotBlank()) recoveredTaskNow else planInputTask)
                startAt = 0
                c.agent.plans.put(convId, BatchPlanner.plan(planTitle, planSteps, 0, ctxTokens))
                android.util.Log.i(GEN_TAG, "batch plan: ${planSteps.size} steps=$planSteps input=${planInputTask.take(120).replace('\n', ' ')} raw=${planRaw.take(300).replace('\n', ' ')}")
            }
            // 3.7.142：把工作区已有网页文件写进每批提示，提前禁止 write 整页覆盖，避免模型写出 4000+ 字才被拒绝白算。
            // 3.7.146：附上 HTML/JS 关键行号索引，模型可直接 edit 指定行，不再为找位置把 500 行文件分段读满 5 次被拒后绕浏览器。
            val existingOutline = webOutline(c)
            // 3.7.153：只有「计划里点名的目标 HTML 已经存在」才从本批工具里移除 write；工作区里有别的
            // 旧 HTML（index.html 等）不能移除 write，否则新建 pelican_bicycle.html 时模型根本建不了文件。
            // 3.7.184：分批技能新建网页时优先使用 App 选好的干净目标文件，避免被旧 index.html 误判成“改已有文件”而移除 write。
            val plannedTarget = batchWebSpec?.target ?: Regex("(?i)([A-Za-z0-9_\\-./\\u4e00-\\u9fa5]+\\.html?)")
                .find(batchTask + "\n" + planSteps.joinToString("\n"))?.value?.trim('"', '\'', '`')?.substringAfterLast('/')
            val plannedTargetExists = plannedTarget != null && java.io.File(c.agent.sandbox.root, plannedTarget).isFile
            val existingWebNote = if (existingWebFiles.isEmpty()) "" else
                "\n\n<existing_files>\n工作区已有文件：${existingWebFiles.joinToString("、")}。" +
                    (if (plannedTargetExists)
                        "目标文件 $plannedTarget 已经存在，本批工具列表已移除 write：只能用 read/edit 修改它；"
                    else
                        "如果目标文件已经存在，只能用 read/edit 修改，禁止调用 write 重写或整页覆盖它；只有确实是新建尚不存在的文件才用 write；") +
                    "任务描述里的「全新任务/不能用已有的文件/不能查记忆」只是不要复用无关旧作品，不是禁止继续修改本任务已经创建的文件；用户说继续时必须在现有原文件上 edit 补全，绝不能新建第二个 HTML 来替代现有目标/换新文件名。" +
                    (if (DeliverableIntent.hasExtraDeliverables(batchTask))
                        "但本次任务明确要求完整项目结构、README/task.md 或最终作品名 HTML：允许并必须创建 task.md、README.md 和主文件验证通过后的那个唯一最终命名 HTML 成品副本，主文件保留；不要把它当成违规变体。" else "") +
                    "缺 import/缺一行用 edit(path=\"文件名\", line=1, new=\"要插入的代码\") 插入，不要重建整个文件，也不要新建变体。不得声称「工作区没有现成文件」，更不得要求用户手动创建空文件、手动粘贴代码或重新启用 write——所有修改必须由你直接用 edit 完成。写入的 content/new 只放纯代码，不要带 ``` 围栏，也不要把「批次N完成」的汇报写进文件内容。" +
                    (if (existingOutline.isNotBlank()) "\n\n<file_outline>\n$existingOutline\n</file_outline>\n需要改哪里就 read(offset=目标行-5, limit<=30) 看附近并 edit；不要整份分段读完。" else "") +
                    "\n</existing_files>"
            val allSteps = ArrayList<AgentStep>()
            val reports = ArrayList<String>()
            var completed = startAt
            var lastOutcome: AgentOutcome? = null
            var failReason: String? = null
            var prevReport = ""
            var partialNote: String? = null
            var batchIdx = startAt
            while (batchIdx < planSteps.size) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                c.agent.plans.put(convId, BatchPlanner.plan(planTitle, planSteps, batchIdx, ctxTokens))
                act(I18n.s(R.string.b37136_batch, (batchIdx + 1).toString(), planSteps.size.toString(), planSteps[batchIdx]))
                var batchDone = false
                var batchError: String? = null
                partialNote = null
                var attempt = 0
                while (attempt < 2 && !batchDone) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // 3.7.139：每批从已完成批次的内容后面继续显示，旧步骤/旧文字不再整块消失再长出来（聊天界面就不会一批一跳）。
                    stepBase = allSteps.toList()
                    agentTextPrefix = if (reports.isEmpty()) "" else reports.joinToString("\n\n") + "\n\n"
                    val prompt = BatchPlanner.batchPrompt(batchTask, planSteps, batchIdx, prevReport, if (attempt > 0) batchError else null, ctxTokens) + existingWebNote
                    // 3.7.153：计划里点名的目标网页已存在时，本批直接移除 write/write_file。
                    // 只靠提示词禁止，模型仍会反复调用 write(path) 且漏写 content，撞上「缺少参数」后被停用，
                    // 接着谎称 write 不可用/文件不存在并让用户手动建文件；移除后只能用 read/edit 改原文件。
                    val batchTools = if (plannedTargetExists) tools.filterNot { it.name == "write" || it.name == "write_file" } else tools
                    val bout = buildLoop(false, false, batchTools).run(runBase + PromptMessage(PromptMessage.USER, prompt))
                    lastOutcome = bout
                    // 3.7.146：去掉模型复述的批次提示词，再累计展示。
                    val cleanedSteps = bout.steps.map { if (it.lead.isBlank()) it else it.copy(lead = BatchPlanner.stripEcho(it.lead)) }
                    allSteps.addAll(cleanedSteps)
                    val toolOk = bout.steps.any { it.status == StepStatus.OK && it.tool != "格式错误" }
                    batchDone = bout.stop == AgentStop.DONE && toolOk
                    // 3.7.152：这一批虽然因读取上限/重复循环提前停下，但已经成功改过文件——算本批已推进，
                    // 不再整批重试（重试会把同样的 edit 再插一遍，导致 HTML 越改越长）。
                    val changedThisBatch = bout.steps.any {
                        it.status == StepStatus.OK && it.tool in setOf("edit", "edit_file", "write", "write_file", "tidy", "delete_file")
                    }
                    val partialDone = !batchDone && changedThisBatch &&
                        (bout.stop == AgentStop.STUCK || bout.stop == AgentStop.REPEATED)
                    if (partialDone) {
                        batchDone = true
                        partialNote = "本批已实际修改文件，执行因「${if (bout.stop == AgentStop.STUCK) "连续失败/读取上限" else "重复循环"}」提前收尾；未能继续补完的内容留到下一批。"
                        android.util.Log.i(GEN_TAG, "batch ${batchIdx + 1}/${planSteps.size} partial progress accepted: stop=${bout.stop}")
                    }
                    if (!batchDone) {
                        batchError = when (bout.stop) {
                            AgentStop.REPEATED -> "同一工具/参数重复循环"
                            AgentStop.STUCK -> "同一错误连续失败"
                            else -> bout.error ?: if (!toolOk) "没有产生有效的工具调用" else "执行未正常结束"
                        }
                        attempt++
                        android.util.Log.w(GEN_TAG, "batch ${batchIdx + 1}/${planSteps.size} attempt $attempt failed: stop=${bout.stop} err=$batchError")
                    }
                }
                if (!batchDone) {
                    failReason = batchError ?: "本批未完成"
                    break
                }
                completed = batchIdx + 1
                c.agent.plans.put(convId, BatchPlanner.plan(planTitle, planSteps, completed, ctxTokens))
                prevReport = partialNote ?: lastOutcome?.finalText?.let { ThinkParser.parse(it, expectThinking = prefix.isNotEmpty()).answer.trim() }
                    .orEmpty().let { BatchPlanner.stripEcho(com.iris.localai.agent.core.GoalIntent.stripDone(it).trim()) }
                // 3.7.144：模型有时把上一批的汇报原样复述一遍，避免聊天里同一段“本批完成”连续出现两次。
                val reportKey = prevReport.replace(Regex("\\s+"), "")
                if (reportKey.isNotBlank() && reports.none { it.replace(Regex("\\s+"), "") == reportKey }) reports.add(prevReport)
                batchIdx = completed
            }
            stepBase = emptyList()
            agentTextPrefix = ""
            steps = allSteps.toList()
            setSteps(steps)
            if (completed < planSteps.size) {
                val msg = "分批执行停在第 ${completed + 1}/${planSteps.size} 批「${planSteps[completed]}」：${failReason ?: "未完成"}。\n" +
                    "已完成 $completed 批，进度卡片保留在工作区；回复「继续」会从这一批接着做。"
                o = AgentOutcome(msg, allSteps.toList(), AgentStop.STUCK, failReason, transcript = lastOutcome?.transcript ?: runBase)
            } else {
                val lastText = lastOutcome?.finalText?.let { ThinkParser.parse(it, expectThinking = prefix.isNotEmpty()).answer.trim() }.orEmpty()
                // 3.7.139：把各批次的简短汇报合并成最终回复（上限 1800 字），过程文字不会在最后收尾时突然被替换成另一段。
                val joined = reports.joinToString("\n\n").trim()
                val summary = when {
                    joined.isNotBlank() && !AgentOutput.looksLikeHtmlOrSceneCode(joined) -> joined.takeLast(1800)
                    lastText.isNotBlank() && !AgentOutput.looksLikeContinueAsk(lastText) && !AgentOutput.looksLikeHtmlOrSceneCode(lastText) -> lastText.takeLast(800)
                    else -> "已按 ${planSteps.size} 个批次完成：${planTitle}。"
                }
                o = AgentOutcome(summary, allSteps.toList(), AgentStop.DONE, transcript = lastOutcome?.transcript ?: runBase)
            }
        } else if (webBuild == null) {
            o = loop.run(runBase)
            if (fixBuild != null) {
                fixProgressHook = null
                // 3.7.128：只有真的完成「定位 → 修改(edit 成功) → 验证(browser 成功)」并且本轮正常结束，才把第 4 步收尾也标完成；
                // 模型没调任何工具、只输出了错误说明就结束时绝不能显示「计划已完成 4 步」，没有步骤就清掉计划。
                val finalStage = if (o.stop == AgentStop.DONE && fixStageNow >= 3) fixBuild.stages.size else fixStageNow
                if (finalStage > 0) c.agent.plans.put(convId, WebBuild.plan(fixBuild, finalStage))
                else c.agent.plans.clear(convId)
            }
        } else if (webBuild.singleShot) {
            // 3.7.166：简单 SVG/2D 页面一次成稿：不拆批次，只做一次最终浏览器验证。
            val root = c.agent.sandbox.root
            val n = webBuild.stages.size
            var lastOutcome: AgentOutcome? = null
            var wrote = false
            var verifyStarted = false
            // 3.7.167：模型在生成回合内写完文件就调用 browser 检查时，步骤一变化就立刻切到第 2/2 步，
            // 不再等整个 loop 返回后才把计划从第 1 步挪到第 2 步。
            fixProgressHook = { st ->
                if (!verifyStarted && WebBuild.browserStarted(st, webBuild.target)) {
                    verifyStarted = true
                    c.agent.plans.put(convId, WebBuild.plan(webBuild, 1))
                    webStagePrefix = I18n.s(R.string.web_build_stage, "2", "$n", webBuild.stages[1].title)
                }
            }
            webStagePrefix = I18n.s(R.string.web_build_stage, "1", "$n", webBuild.stages[0].title)
            act(webStagePrefix!!.trim().trimEnd('·', ' '))
            for (attempt in 0 until 2) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val targetFile = WebBuild.resolve(root, webBuild.target)
                val info = WebBuild.fileInfo(root, webBuild.target)
                val partial = targetFile.isFile && targetFile.length() > 0L && !WebBuild.looksComplete(root, webBuild.target)
                val prompt = if (partial) WebBuild.singleContinuePrompt(webBuild, info) else WebBuild.singlePrompt(webBuild, info, retry = attempt > 0)
                val prev = lastOutcome
                // 3.7.173：文件已有半成品时用干净的 runBase + 续写提示，不把最初「第一次写完整页」的提示带进上下文，
                // 否则小模型会一直重新整页写而不是 append 剩余部分。
                val runInput = if (!partial && prev?.transcript?.isNotEmpty() == true) {
                    prev.transcript + PromptMessage(PromptMessage.USER, prompt)
                } else {
                    runBase + PromptMessage(PromptMessage.USER, prompt)
                }
                lastOutcome = loop.run(runInput)
                val f = WebBuild.resolve(root, webBuild.target)
                val text = if (f.isFile) runCatching { f.readText() }.getOrNull().orEmpty() else ""
                if (f.isFile && f.length() > 0L && (text.contains("<html", true) || text.contains("<svg", true))) {
                    wrote = true
                    break
                }
                android.util.Log.w(GEN_TAG, "single web build no html (attempt ${attempt + 1})")
            }
            if (!wrote) {
                webStagePrefix = null
                val msg = "网页还没生成出来：没有把内容写进 ${webBuild.target}。\n回复「继续」可以重试一次。"
                o = AgentOutcome(msg, lastOutcome?.steps ?: steps, AgentStop.ERROR, "没有写入 ${webBuild.target}")
            } else {
                // 3.7.173：文件没写到 </html>（被截断/模型提前停下）时，用全新的 runBase + 续写提示只让模型补剩余部分，
                // 不带最初的「第一次写完整页」提示；每一轮都重新带当前行数和末尾片段，最多补 3 次，文件没有增长就停止。
                var contAttempt = 0
                var lastBytes = WebBuild.resolve(root, webBuild.target).let { if (it.isFile) it.length() else 0L }
                while (contAttempt < 3 && !WebBuild.looksComplete(root, webBuild.target)) {
                    contAttempt++
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val info = WebBuild.fileInfo(root, webBuild.target)
                    lastOutcome = loop.run(
                        runBase + PromptMessage(PromptMessage.USER, WebBuild.singleContinuePrompt(webBuild, info))
                    )
                    val nowBytes = WebBuild.resolve(root, webBuild.target).let { if (it.isFile) it.length() else 0L }
                    if (nowBytes <= lastBytes) break
                    lastBytes = nowBytes
                }
                WebBuild.ensureClosed(root, webBuild.target)
                var verified = WebBuild.isBrowserVerified(lastOutcome?.steps.orEmpty(), webBuild.target)
                if (!verifyStarted) c.agent.plans.put(convId, WebBuild.plan(webBuild, 1))
                if (!verified) {
                    webStagePrefix = I18n.s(R.string.web_build_stage, "2", "$n", webBuild.stages[1].title)
                    act(webStagePrefix!!.trim().trimEnd('·', ' '))
                    val prev = lastOutcome
                    val verifyInput = if (prev?.transcript?.isNotEmpty() == true) {
                        prev.transcript + PromptMessage(PromptMessage.USER, WebBuild.singleVerifyPrompt(webBuild))
                    } else {
                        runBase + PromptMessage(PromptMessage.USER, WebBuild.singleVerifyPrompt(webBuild))
                    }
                    lastOutcome = loop.run(verifyInput)
                    WebBuild.ensureClosed(root, webBuild.target)
                    verified = WebBuild.isBrowserVerified(lastOutcome?.steps.orEmpty(), webBuild.target)
                }
                webStagePrefix = null
                val info = WebBuild.fileInfo(root, webBuild.target)
                if (verified) {
                    c.agent.plans.put(convId, WebBuild.plan(webBuild, n))
                    val rawFinal = lastOutcome?.finalText?.trim().orEmpty()
                    val tail = if (rawFinal.isNotBlank() && !AgentOutput.looksLikeContinueAsk(rawFinal) && !AgentOutput.looksLikeHtmlOrSceneCode(rawFinal)) rawFinal.takeLast(500) else ""
                    val summary = buildString {
                        if (tail.isNotBlank()) append(tail).append("\n\n")
                        append("网页已完整写入工作区：").append(webBuild.target)
                        if (info != null) append("（").append(info.lines).append(" 行 / ").append(info.bytes).append(" 字节）")
                        append("，并已通过浏览器打开检查。")
                    }
                    o = AgentOutcome(summary, lastOutcome?.steps ?: steps, AgentStop.DONE, transcript = lastOutcome?.transcript ?: runBase)
                } else {
                    c.agent.plans.put(convId, WebBuild.plan(webBuild, 1))
                    val msg = "网页已写入 ${webBuild.target}（${info?.lines ?: 0} 行），但自动浏览器验证还没通过（页面空白或脚本报错）。\n回复「继续」可接着修。"
                    o = AgentOutcome(msg, lastOutcome?.steps ?: steps, AgentStop.ERROR, "浏览器验证未通过")
                }
            }
        } else {
            // 3.7.180：3 个可运行阶段逐个跑；第 1 阶段必须通过「可运行骨架」校验，收尾自动补一次浏览器验证。
            val n = webBuild.stages.size
            val root = c.agent.sandbox.root
            var lastOutcome: AgentOutcome? = null
            var failedStage = -1
            var failReason: String? = null
            val startAt = webBuild.startStage.coerceIn(0, n)
            if (startAt > 0) c.agent.plans.put(convId, WebBuild.plan(webBuild, startAt))
            for (idx in startAt until n) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val stage = webBuild.stages[idx]
                c.agent.plans.put(convId, WebBuild.plan(webBuild, idx))
                webStagePrefix = I18n.s(R.string.web_build_stage, "${idx + 1}", "$n", stage.title)
                act(webStagePrefix!!.trim().trimEnd('·', ' '))
                val before = WebBuild.fingerprint(root, webBuild.target)
                var attempt = 0
                var changed = false
                var skeletonMissing = false
                while (attempt < 2) {
                    val info = WebBuild.fileInfo(root, webBuild.target)
                    val prompt = WebBuild.stagePrompt(webBuild, idx, info, retry = attempt > 0)
                    val prev = lastOutcome
                    val runInput = if (prev?.transcript?.isNotEmpty() == true) {
                        prev.transcript + PromptMessage(PromptMessage.USER, prompt)
                    } else {
                        runBase + PromptMessage(PromptMessage.USER, prompt)
                    }
                    lastOutcome = loop.run(runInput)
                    val after = WebBuild.fingerprint(root, webBuild.target)
                    val fileChanged = if (idx == 0) after != null && !after.startsWith("0:") else after != null && after != before
                    val runnable = idx != 0 || WebBuild.hasRunnableSkeleton(root, webBuild.target, webBuild.task)
                    changed = fileChanged && runnable
                    if (changed) break
                    skeletonMissing = fileChanged && !runnable
                    attempt++
                    android.util.Log.w(GEN_TAG, "web build stage ${idx + 1}/$n no valid file change (attempt $attempt)")
                }
                if (!changed) {
                    failedStage = idx
                    failReason = if (skeletonMissing) {
                        "第 ${idx + 1}/$n 阶段「${stage.title}」写出的页面缺少渲染循环或可见对象，打开会黑屏/空白"
                    } else {
                        "第 ${idx + 1}/$n 阶段「${stage.title}」没有把代码写进 ${webBuild.target}"
                    }
                    break
                }
                android.util.Log.i(GEN_TAG, "web build stage ${idx + 1}/$n done: ${WebBuild.fileInfo(root, webBuild.target)?.lines ?: 0} lines")
                c.agent.plans.put(convId, WebBuild.plan(webBuild, idx + 1))
            }
            var verified = false
            if (failedStage < 0) {
                WebBuild.ensureClosed(root, webBuild.target)
                verified = WebBuild.isBrowserVerified(lastOutcome?.steps.orEmpty(), webBuild.target)
                if (!verified) {
                    // 3.7.180：最后一阶段若没真正打开验证，App 再补一轮只做浏览器验证/最小修复。
                    val prev = lastOutcome
                    val prompt = WebBuild.verifyPrompt(webBuild)
                    val verifyInput = if (prev?.transcript?.isNotEmpty() == true) {
                        prev.transcript + PromptMessage(PromptMessage.USER, prompt)
                    } else {
                        runBase + PromptMessage(PromptMessage.USER, prompt)
                    }
                    lastOutcome = loop.run(verifyInput)
                    WebBuild.ensureClosed(root, webBuild.target)
                    verified = WebBuild.isBrowserVerified(lastOutcome?.steps.orEmpty(), webBuild.target)
                }
                if (!verified) {
                    failedStage = n - 1
                    failReason = "浏览器验证未通过（页面空白、黑屏或有脚本错误）"
                }
            }
            webStagePrefix = null
            if (failedStage >= 0) {
                c.agent.plans.put(convId, WebBuild.plan(webBuild, failedStage))
                val info = WebBuild.fileInfo(root, webBuild.target)
                val msg = "网页还没生成完成：停在第 ${failedStage + 1}/$n 阶段「${webBuild.stages[failedStage].title}」，$failReason。\n" +
                    "已写入的部分保存在工作区 ${webBuild.target}" + (info?.let { "（${it.lines} 行）" } ?: "") + "；回复「继续」可以接着做。"
                o = AgentOutcome(msg, lastOutcome?.steps ?: steps, AgentStop.ERROR, failReason)
            } else {
                c.agent.plans.put(convId, WebBuild.plan(webBuild, n))
                val info = WebBuild.fileInfo(root, webBuild.target)
                val rawFinal = lastOutcome?.finalText?.trim().orEmpty()
                val tail = if (rawFinal.isNotBlank() && !AgentOutput.looksLikeContinueAsk(rawFinal) && !AgentOutput.looksLikeHtmlOrSceneCode(rawFinal)) rawFinal.takeLast(600) else ""
                val summary = buildString {
                    if (tail.isNotBlank()) append(tail).append("\n\n")
                    append("网页已按 ").append(n).append(" 个阶段完成并写入工作区：").append(webBuild.target)
                    if (info != null) append("（").append(info.lines).append(" 行 / ").append(info.bytes).append(" 字节）")
                    append("，并已通过浏览器打开检查。")
                }
                o = AgentOutcome(summary, lastOutcome?.steps ?: steps, AgentStop.DONE, transcript = lastOutcome?.transcript ?: runBase)
            }
        }
        outcome = o
        // only the final answer is spoken (no tool blocks, no reasoning). 2.1.9: most of it
        // already went out while it streamed; finish speaks what is still unsaid, once.
        voiceStream?.finish(ThinkParser.parse(o.finalText, expectThinking = prefix.isNotEmpty()).answer)
        android.util.Log.i(GEN_TAG, "agent: stop=${o.stop} steps=${o.steps.size} tools=${tools.size}" + (o.error?.let { " error=$it" } ?: ""))
        if (o.stop == AgentStop.MAX_STEPS && !ag.unlimitedSteps) notice.value = I18n.s(R.string.chat_18bd6b, ag.maxSteps)
        if (o.stop == AgentStop.REPEATED) notice.value = I18n.s(R.string.b364_agent_repeat) // 3.6.4
        if (o.stop == AgentStop.STUCK) notice.value = I18n.s(R.string.b37133_stuck) // 3.7.133：连续相同失败/无法解决
    } catch (e: kotlinx.coroutines.CancellationException) {
        cancelled = true
        throw e
    } catch (t: Throwable) {
        android.util.Log.w(GEN_TAG, "agent run failed", t)
        failure = t.message ?: t.javaClass.simpleName
    } finally {
        agentRunning = false
        SystemStatus.update { it.copy(agentRunning = false, tool = null, toolGroup = null) }
        _permissionAsk.value?.let { it.answer.cancel(); _permissionAsk.value = null }
        timer.finish()
        val o = outcome
        // 生图结果只在工具卡片里显示一次（不再追加到回复正文，避免同一张图出现两次）。
        val rawFinalText = (o?.finalText ?: (_stream.value?.text ?: "")).let {
            if (disableThinking) com.iris.localai.engine.ThinkSwitch.hideThinking(it)
            else normalizeAgentThinkingPrefix(it, prefix.isNotEmpty())
        }.let { com.iris.localai.agent.core.GoalIntent.stripDone(it) }.trim()
        // 3.7.169：防御性去掉仍停在流式预览阶段的临时写入卡；它不是真正执行过的步骤。
        // 3.7.204：优先保留 AgentLoop 返回的完整步骤列表（o.steps）。3.7.203 的「已保留 15 个步骤」
        // 提示来自 AgentLoop，但最终消息若只保存界面变量 steps 的子集（例如只有 2 步），重启/导出/
        // 下一轮步骤摘要都会丢掉前面做过的步骤，模型看起来就像忘了之前做过什么。
        // 3.7.240：正式 edit/write 步骤会沿用流式预览卡 id（live-write-N），旧过滤把已执行成功的
        // 修改步骤全部丢掉，界面/导出/下一轮摘要里只剩 read/browser，看起来像「没改文件」，模型也
        // 会忘记自己改过哪里。只丢弃仍停在 RUNNING 的临时预览卡。
        val finalSteps = (o?.steps?.takeIf { it.isNotEmpty() } ?: steps)
            .filterNot { it.id.startsWith("live-write-") && it.status == StepStatus.RUNNING }.map { st ->
            if (st.status == StepStatus.RUNNING || st.status == StepStatus.ASKING)
                st.copy(status = StepStatus.ERROR, result = if (cancelled) I18n.s(R.string.chat_829778) else I18n.s(R.string.chat_cf0a3e))
            else st
        }
        val err = failure ?: o?.error
        // 3.7.153：不再给用户留一个完全空白的气泡；没报错却没正文时提示可以「继续」重试。
        val finalText = rawFinalText.ifBlank {
            if (err == null && !cancelled) "这次没有生成有效回复，请回复「继续」或重试。" else rawFinalText
        }
        conversation.update { conv ->
            conv.copy(messages = conv.messages.map {
                if (it.id != reply.id) it
                else it.copy(
                    content = finalText,
                    agentSteps = finalSteps,
                    agentStop = o?.stop?.name,
                    stats = runStats ?: lastStats,
                    outputChars = timer.chars,
                    outputMs = timer.outputMs(),
                    totalMs = timer.totalMs(),
                    interrupted = cancelled,
                    error = err?.takeIf { finalText.isBlank() } ?: it.error.takeIf { _ -> reply.id in stalledIds },
                )
            })
        }
        if (err != null && finalText.isNotBlank()) notice.value = err
        fixProgressHook = null
        agentTranscript = o?.transcript?.takeIf { it.isNotEmpty() && !cancelled && finalText.isNotBlank() }
            ?.let { AgentTranscript(convId, reply.id, finalText, it) }
        _stream.value = null
        if (streamingId.value == reply.id) streamingId.value = null
        if (background) GenerationMonitor.finish(convId, timer.chars, cancelled)
        if (!cancelled && voiceOut == null) _replyFinished.tryEmit(err == null)
        conversation.update { it.copy(updatedAt = System.currentTimeMillis()) }
        persist()
        if (!cancelled && voiceOut == null && err == null && finalText.isNotBlank()) suggestMemory(convId, reply.id)
        plan?.let { pl ->
            // 3.7.202：上下文胶囊显示的是「下一次会发给模型的上下文」，不是刚刚结束的这次
            // 长任务内部 transcript / KV 大小。只有 transcript 还能被下一轮续聊复用时才按它
            // 计；否则下一轮会从保存的对话重建提示词，改用 freshPromptTokens，避免长任务结束后
            // 2 条消息的对话一直卡在 100% 和假性的「上下文已满」提醒。
            val currentTranscript = agentTranscript
            val transcriptTokens = currentTranscript?.messages?.sumOf { TokenEstimator.message(it.content) } ?: 0
            val replyTokens = TokenEstimator.estimate(finalText)
            val freshWithReply = if (freshPromptTokens > 0) freshPromptTokens + replyTokens
                else pl.estimatedTokens + replyTokens
            val next = AgentOutput.nextContext(
                transcriptTokens = transcriptTokens,
                freshPromptTokens = freshWithReply,
                contextTokens = ctxTokens,
                userMax = eff.maxNewTokens,
            )
            // 下一轮不会复用的旧 transcript 直接丢掉，避免它继续占内存/误导后续续聊。
            if (currentTranscript != null && !next.continuesTranscript) {
                agentTranscript = null
                AgentTranscriptPersist.remove(getApplication(), convId)
            } else if (currentTranscript != null) {
                // 3.7.204：同时落盘，退出重进 App 后仍能恢复完整 transcript 与实测上下文用量。
                AgentTranscriptPersist.save(getApplication(), currentTranscript, next.tokens, ctxTokens)
            }
            recordUsage(convId, pl, lastStats, finalText, ready,
                agentPromptTokens = next.tokens, forcePrompt = true)
        }
        // 3.7.208：上下文满停下后胶囊保持在停止线附近（而不是退回很小的估算值），用户能直接看到为什么停下。
        contextFullAtTokens?.let { used -> measured.update { it + (convId to used) } }
    }
}

/**
 * The previous run's transcript + the new user turn, when the new turn directly follows that
 * run's answer (same conversation, nothing edited or compacted, same system prompt) and it fits
 * [budget]; null = build the prompt from the chat history as usual.
 */
internal fun ChatViewModel.continuedAgentBase(convId: String, replyId: String, base: List<PromptMessage>, folded: Int, budget: Int): List<PromptMessage>? {
    val t = agentTranscript ?: return null
    if (t.convId != convId || folded > 0) return null
    val msgs = conversation.value.messages
    val i = msgs.indexOfFirst { it.id == replyId }
    if (i < 2) return null
    val user = msgs[i - 1].takeIf { it.role == Role.USER } ?: return null
    val prev = msgs[i - 2]
    if (prev.id != t.anchorId || prev.content.trim() != t.anchorText) return null
    val newUser = base.lastOrNull()?.takeIf { it.role == PromptMessage.USER } ?: return null
    if (user.content.isBlank()) return null
    // 3.7.1 第二包：上一轮的系统提示末尾带着工作区清单，比较时去掉
    if (com.iris.localai.agent.core.WorkspaceNotes.baseSystem(t.messages.firstOrNull()?.content) != base.firstOrNull()?.content) return null
    fun size(m: List<PromptMessage>) = m.sumOf { TokenEstimator.message(it.content) }
    val next = t.messages + newUser
    if (size(next) <= budget) return next
    // over budget → shorten the earlier tool outputs instead of rebuilding from the chat
    // history (which kept only ~50 chars of each result, so found facts were lost).
    val short = next.mapIndexed { idx, m ->
        if (idx < next.size - 1 && m.role == PromptMessage.USER && m.content.startsWith("<tool_response>"))
            m.copy(content = AgentLoop.shortenToolOutput(m.content, AgentLoop.EARLIER_KEEP))
        else m
    }
    return short.takeIf { size(it) <= budget }
}

/** The 补充 the running 智能体 has not read yet → one note for its next step (also kept on the request). */
internal fun ChatViewModel.takeAgentNotes(convId: String): String? {
    val notes = sendQueue.takeAgentNotes(convId)
    if (notes.isEmpty()) return null
    _queued.value = sendQueue.all
    val lastUser = conversation.value.messages.lastOrNull { it.role == Role.USER }
    if (lastUser != null && conversation.value.id == convId) {
        val add = notes.joinToString("\n") { "（补充）" + it.text.trim() }
        conversation.update { conv -> conv.copy(messages = conv.messages.map { if (it.id == lastUser.id) it.copy(content = it.content.trimEnd() + "\n\n" + add) else it }) }
        persist()
    }
    return SendIntent.agentNote(notes.map { it.text })
}

/** 能闭合一次工具调用的字符；流式片段不含这些时不必重扫整段。 */
private const val CALL_END_CHARS = ">)}]`\n"


/** 3.7.58: 删掉「懂梗助手」后——短句里像在说梗/主播/人名/事件的，直接在最新用户消息后催模型先联网搜，别反问。 */
private val LOOKUP_CUE = Regex("什么梗|什么意思|啥意思|什么鬼|啥梗|是谁|什么来头|怎么回事|是不是|算不算|开播|直播|塌房|官宣|热搜|新版本|赛季|比赛|战队|选手|主播|up主|来了|是什么")
private fun lookupNudge(userText: String, tools: List<AgentTool>): String {
    if (!tools.any { it.name == "web" || it.name == "web_search" }) return ""
    val t = userText.trim()
    if (t.isEmpty() || t.length > 30 || t.contains('\n')) return ""
    if (!LOOKUP_CUE.containsMatchIn(t)) return ""
    return "\n\n<auto_lookup>\n用户这句「" + t + "」可能是在说你不认识的网络梗/主播/人名/新词/事件：不要反问「你是指什么 / 想让我帮你做什么」，也不要问「要不要我搜」——先直接调用 web(query=\"" + t + " 什么梗 什么意思\")（或 web_search）搜一下，查清楚后用 1~2 句解释，再按当前角色和上下文直接回答或接话；如果确实是普通问候/闲聊就正常回答。\n</auto_lookup>"
}


/** 3.7.59: 回答「你能干嘛」时列出的真实能力（按本轮实际启用的工具生成）。 */
private fun capabilityLines(tools: List<AgentTool>, vision: Boolean): List<String> {
    val names = tools.map { it.name }.toSet()
    val lines = ArrayList<String>()
    lines += "- 本地离线聊天、问答、写作、翻译、总结"
    if (vision) lines += "- 看图，识别、提取或翻译图片里的文字和内容"
    if ("image_search" in names) lines += "- 你发图片后，反查图片出处、人物、作品、画师、同款等"
    if ("web" in names || "web_search" in names) lines += "- 联网搜索实时信息（新闻、价格、版本、天气等）和读网页"
    if ("browser" in names) lines += "- 打开并操作网页（比如找视频、看页面）"
    if ("generate_image" in names) lines += "- 生成或修改图片"
    if ("generate_video" in names) lines += "- 生成带声音的短视频（例如「生成一段 3 秒的…视频」）"
    if (names.any { it == "list" || it == "read" || it == "write" || it == "edit" || it == "tidy" }) lines += "- 读写、整理工作区里的文件"
    if ("memory" in names) lines += "- 记住你的偏好和长期信息"
    if ("skill" in names) lines += "- 使用已安装的技能"
    if (names.any { it.startsWith("mcp_") }) lines += "- 调用你接入的 MCP 工具"
    return lines
}

private fun capabilityBlock(tools: List<AgentTool>, vision: Boolean): String =
    "\n\n<capability_question>\n用户是在问你能做什么/有什么功能：直接用自然的中文口头回答（可以用简短列表），只提下面真实可用的能力，不要逐个念内部工具名，不要调用任何工具，不要要求用户上传图片。\n" +
        capabilityLines(tools, vision).joinToString("\n") + "\n</capability_question>"

/** 3.7.218：本地直接回答「你能干嘛」，不调用模型、不加载智能体提示。 */
private fun capabilityReply(tools: List<AgentTool>, vision: Boolean): String = buildString {
    append("我可以帮你做这些事：\n")
    for (line in capabilityLines(tools, vision)) append("\n• ").append(line.removePrefix("- "))
    append("\n\n想试哪个？直接说需求就行。")
}


/** 3.7.59：从用户这句话（或紧邻的上一句「这个/链接」）里找完整网址。 */
private val URL_FIND = Regex("(?i)https?://[A-Za-z0-9\\-._~:/?#@!$&'*+,;=%]+|(?:www\\.)?(?:[a-z0-9-]+\\.)+(?:com|cn|org|net|io|dev|app|me|top|xyz|edu|gov)(?:/[A-Za-z0-9\\-._~:/?#@!$&'*+,;=%]*)?")
private fun urlsIn(text: String): List<String> = URL_FIND.findAll(text).map {
    it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '。', '，', '；', '！', '？', '）', '】')
}.filter { it.length >= 4 }.distinct().toList()
private fun directUrlFor(messages: List<ChatMessage>, userTextNow: String): String? {
    urlsIn(userTextNow).firstOrNull()?.let { return it }
    if (Regex("这个|链接|地址|网址|仓库|页面|它|下载|打开|访问|apk|release|github", RegexOption.IGNORE_CASE).containsMatchIn(userTextNow)) {
        for (m in messages.filter { it.role == Role.USER }.takeLast(5).dropLast(1).asReversed()) {
            urlsIn(m.content).firstOrNull()?.let { return it }
        }
    }
    return null
}
private fun explicitSearchWanted(text: String): Boolean =
    Regex("搜一下|搜搜|搜索|搜网页|上网搜|网上搜|查资料|百度一下|谷歌一下|百度搜|必应搜").containsMatchIn(text)


/** 3.7.151：从 runAgentReply 拆出来的进度直答构造逻辑（避免巨型 suspend 方法触发 R8/ART VerifyError）。 */
private fun buildProgressOutcome(c: com.iris.localai.AppContainer, convId: String, userTextNow: String, lastAssistantReportNow: String): AgentOutcome? {
    val stepsNow = c.agent.plans.get(convId)?.steps.orEmpty()
    val ps = com.iris.localai.agent.tools.PlanStatus.DONE
    val sk = com.iris.localai.agent.tools.PlanStatus.SKIPPED
    val progressReportNow = BatchPlanner.extractProgressReport(lastAssistantReportNow)
    val wantsProject = userTextNow.contains("项目") || userTextNow.contains("总进度") || userTextNow.contains("整体") || userTextNow.contains("完成多少")
    val projectFilesNow = runCatching {
        c.agent.sandbox.root.walkTopDown().maxDepth(2)
            .filter { it.isFile && it.length() > 0 && it.extension.lowercase() in setOf("html", "htm", "js", "css") && !it.name.startsWith(".") }
            .take(6).map { f ->
                val rel = f.relativeTo(c.agent.sandbox.root).path
                val n = runCatching { f.readLines().size }.getOrDefault(0)
                "$rel（${n} 行）"
            }.joinToString("、")
    }.getOrDefault("")
    val doneRaw = if (progressReportNow.contains("剩余")) progressReportNow.substringBefore("剩余").trim().trimEnd('。', '，', ',') else progressReportNow
    val doneText = doneRaw.replace(Regex("^(本批任务完成|本批完成|已完成)[：:]\\s*"), "").lines()
        .filterNot { it.trim().removePrefix("- ").startsWith("还剩") }.joinToString(" ").trim()
    val remainText = if (progressReportNow.contains("剩余")) progressReportNow.substringAfter("剩余").trim()
        .replace(Regex("留到后续批次.*$"), "").trim().trimEnd('。', '，', ',') else ""
    val itemCount = { t: String ->
        t.replace(Regex("（[^）]*）|\\([^)]*\\)"), "")
            .split(Regex("[、，,；;]|以及|和|与")).map { it.trim() }.count { it.length >= 2 }
    }
    val doneUnits = itemCount(doneText)
    val remainUnits = itemCount(remainText)
    val donePct = when {
        remainUnits == 0 && doneUnits > 0 -> 100
        doneUnits + remainUnits > 0 -> (((doneUnits * 100f) / (doneUnits + remainUnits) / 5f).toInt() * 5).coerceIn(0, 95)
        else -> -1
    }
    val remainPct = if (donePct >= 0) 100 - donePct else -1
    val doneCount = stepsNow.count { it.status == ps || it.status == sk }
    val nextIdx = stepsNow.indexOfFirst { it.status != ps && it.status != sk }
    val body = if (stepsNow.isNotEmpty() && !wantsProject) {
        buildString {
            append("目前进度：$doneCount/${stepsNow.size} 批已完成。\n")
            stepsNow.forEachIndexed { i, st ->
                val mark = when (st.status) {
                    ps -> "✅"; com.iris.localai.agent.tools.PlanStatus.DOING -> "🔨"; sk -> "⏭"
                    else -> "⬜"
                }
                append("- $mark ${i + 1}. ${st.text}\n")
            }
            if (nextIdx >= 0) append("下一批：第 ${nextIdx + 1} 批「${stepsNow[nextIdx].text}」\n") else append("所有批次已完成。\n")
            if (progressReportNow.isNotBlank()) append("\n最近进度说明：\n").append(progressReportNow.takeLast(600)).append("\n")
            if (nextIdx >= 0) append("回复「继续」我会从第 ${nextIdx + 1} 批接着做。")
        }.trim()
    } else if (stepsNow.isNotEmpty() || progressReportNow.isNotBlank() || projectFilesNow.isNotBlank()) {
        buildString {
            append("项目总进度（按最新汇报估算）：\n")
            if (doneText.isNotBlank()) {
                append("- 已完成")
                if (donePct >= 0) append("约 ").append(donePct).append("%")
                append("：").append(doneText.takeLast(400)).append("\n")
            } else if (remainText.isNotBlank()) {
                append("- 已完成：暂无新的完成汇报\n")
            }
            if (remainText.isNotBlank()) {
                append("- 还没做")
                if (remainPct >= 0) append("约 ").append(remainPct).append("%")
                append("：").append(remainText.take(400)).append("\n")
            } else if (doneText.isNotBlank()) {
                append("- 还没做：无，按最新汇报已全部完成\n")
            }
            if (stepsNow.isNotEmpty()) {
                append("- 分批进度：").append(doneCount).append("/").append(stepsNow.size).append(" 批已完成")
                if (nextIdx >= 0) append("，下一批：第 ${nextIdx + 1} 批「${stepsNow[nextIdx].text}」")
                append("\n")
            }
            if (projectFilesNow.isNotBlank()) append("- 工作区文件：").append(projectFilesNow).append("\n")
            if (doneText.isBlank() && remainText.isBlank()) append("- 进度说明：暂无新的完成汇报，目前只有工作区文件。\n")
            append("百分比按最近一次汇报里的已完成项数 / 剩余项数估算；下一步：回复「继续」我会接着把剩余部分做完。")
        }.trim()
    } else ""
    return if (body.isNotBlank()) AgentOutcome(body, emptyList(), AgentStop.DONE) else null
}


/** 3.7.151：已有网页文件的关键行号索引（从 runAgentReply 拆出，减小方法体积）。 */
private fun webOutline(c: com.iris.localai.AppContainer): String = runCatching {
    c.agent.sandbox.root.walkTopDown().maxDepth(2)
        .filter { it.isFile && it.length() in 1..400_000 && it.extension.lowercase() in setOf("html", "htm", "js", "css") && !it.name.startsWith(".") }
        .take(2)
        .mapNotNull { f ->
            val rel = f.relativeTo(c.agent.sandbox.root).path
            BatchPlanner.fileOutline(rel, f.readLines()).takeIf { it.isNotBlank() }
        }.joinToString("\n")
}.getOrDefault("")

/** 3.7.151：工作区已有网页文件摘要（从 runAgentReply 拆出）。 */
private fun webFileSummary(c: com.iris.localai.AppContainer): List<String> = runCatching {
    c.agent.sandbox.root.walkTopDown().maxDepth(2)
        .filter { it.isFile && it.length() > 0 && it.extension.lowercase() in setOf("html", "htm", "js", "css") && !it.name.startsWith(".") }
        .take(8).map { it.relativeTo(c.agent.sandbox.root).path + "（${it.length()} 字节）" }.toList()
}.getOrDefault(emptyList())


/**
 * 3.7.191：模板预填 <think> 时，模型输出常是「推理…</think>正文」而没有开头标签；
 * 保存最终消息前补上 <think>，保证界面思考块、完整导出（Markdown/TXT/JSON）都能取出思考过程。
 * 只在确实出现 </think> 时补，避免把普通无标签回答误包成思考；已有 <think> 不重复添加。
 */
internal fun normalizeAgentThinkingPrefix(raw: String, thinkingPrefilled: Boolean): String {
    if (!thinkingPrefilled || raw.isBlank()) return raw
    if (raw.contains("<think>", ignoreCase = true)) return raw
    if (!raw.contains("</think>", ignoreCase = true)) return raw
    return "<think>\n" + raw
}

/**
 * 3.7.219：智能体/持续模式运行中的流式预览——思考阶段只显示思考块，思考结束后把正文也一起拼进去，
 * 让 AnswerBody 逐字流式显示最终回复（不用等整轮结束才一次性出现）。
 * 输入已由 AgentLoop 的 ToolCallParser.visibleText 隐藏工具调用块；这里只负责按思考/正文拆分并重建
 * 带 `<think>` 标签的预览串。关闭思考时直接返回正文。
 */
internal fun agentStreamPreview(raw: String, thinkingEnabled: Boolean): String? {
    if (raw.isBlank()) return null
    if (!thinkingEnabled) {
        val parts = ThinkParser.parse(raw, expectThinking = false)
        val answer = parts.answer.trim()
        // 前面补一个闭合的 </think>：即使界面这轮仍按「支持思考」解析预览，也会把这段当正文而不是思考。
        return answer.takeIf { it.isNotEmpty() }?.let { "</think>\n\n$it" }
    }
    // 有标签（<think> / </think>）按标签拆；没有标签时沿用原逻辑：思考开启且模板没输出标签的短文本先当思考，
    // 直到出现 </think> 再把后面的正文流式显示出来。
    val tagged = if (raw.contains("<think>", ignoreCase = true) || raw.contains("</think>", ignoreCase = true)) raw
        else "<think>\n$raw"
    val parts = ThinkParser.parse(tagged, expectThinking = true)
    val thinking = parts.thinking.trim('\n')
    val answer = parts.answer.trim()
    if (thinking.isBlank() && answer.isEmpty() && !parts.thinkingOpen) return null
    return buildString {
        append("<think>\n")
        append(thinking)
        if (!parts.thinkingOpen) {
            append("\n</think>\n\n")
            append(answer)
        }
    }
}

/**
 * 3.7.178：旧版智能体/持续模式运行中的流式预览只保留思考部分（保留给旧调用/单测兼容）。
 */
internal fun agentThinkingStreamText(raw: String): String? {
    if (raw.isBlank()) return null
    val tagged = if (raw.contains("<think>", ignoreCase = true) || raw.contains("</think>", ignoreCase = true)) raw
        else "<think>\n$raw"
    val parts = ThinkParser.parse(tagged, expectThinking = true)
    val thinking = parts.thinking.trim('\n')
    if (thinking.isBlank() && !parts.thinkingOpen) return null
    return buildString {
        append("<think>\n")
        append(thinking)
        if (!parts.thinkingOpen) append("\n</think>\n\n")
    }
}
