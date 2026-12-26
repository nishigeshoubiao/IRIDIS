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
import com.iris.localai.agent.core.GenuiNative
import com.iris.localai.agent.core.Args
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
    // 3.7.85：MobiInfer 智能体工具循环禁用思考：思考开启时每一轮工具调用前都会先写一大段
    // reasoning（32K/64K 下最多到 8K tokens），工具调用要等几分钟；关掉后工具步骤直接出调用，
    // 复用 server-first KV 前缀。普通聊天仍保留思考开关。
    val mobiAgent = ready?.model?.format == ModelFormat.MOBI
    val disableThinking = !eff.thinking || voiceOut != null || fastReply || mobiAgent
    var toolCues = 0
    // 边生成边开口: the answer turn is spoken sentence by sentence while it streams.
    val voiceStream = voiceOut?.let { AgentVoiceStream(it) }
    val prefix = if (details?.thinkingPrefilled == true && !disableThinking) "<think>" else ""
    val history = c.agent.history
    val memoryOn = c.agent.memorySettings.current.enabled
    // r5：对话模式里的手机指令只带 [only] 里的工具（phone），其余工具说明不进提示。
    // 3.7.100：用户这轮明确要生图时强制重查一次生图模型，避免刚启动/刚更新时 60 秒缓存里还是 false，generate_image 漏给模型。
    val imgRequestNow = com.iris.localai.agent.core.PromptIntent.isImageRequest(
        conversation.value.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty().trim())
    val imageGenReady = if (imgRequestNow) c.agent.imageGenOnCached(fresh = true) else c.agent.imageGenOnCached()
    // 3.7.123：和生图一样——用户这轮明确要生成视频时强制重查一次视频模型，generate_video 不漏给模型。
    val videoRequestNow = com.iris.localai.agent.core.PromptIntent.isVideoRequest(
        conversation.value.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty().trim())
    val videoGenReady = if (videoRequestNow) c.agent.videoGenOnCached(fresh = true) else c.agent.videoGenOnCached()
    var tools = TurnAgent.tools(AgentTools.enabled(ag, history != null, memoryOn, c.agent.knowledge.nonEmptyCached(), imageGenReady, videoGenReady), { it.name }, ag.agentMode, only)
    val ctxTokens = details?.contextLength?.takeIf { it > 0 } ?: eff.contextLength
    // the turn cap scales with the window (was min(最大生成长度, 1536) — long writes were cut).
    val maxNew = AgentOutput.maxNew(eff.maxNewTokens, ctxTokens)
    val sampling = c.engine.samplingFor(disableThinking).copy(maxNewTokens = maxNew, contextShift = false)
    streamingId.value = reply.id
    val timer = ReplyTimer().also { liveTimer = it }
    var steps: List<AgentStep> = emptyList()
    var agentCalls = 0
    /** 3.7.123：分阶段制作网页时，状态胶囊显示当前阶段（而不是第 N 轮）。 */
    var webStagePrefix: String? = null
    /** 3.7.127：修复已有网页任务的 4 阶段进度（callbacks.onSteps 里推进）。 */
    var fixProgressHook: ((List<AgentStep>) -> Unit)? = null
    var fixStageNow = 0
    var outcome: AgentOutcome? = null
    var lastStats: GenerationStats? = null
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
        conversation.update { conv -> conv.copy(messages = conv.messages.map { if (it.id == reply.id) it.copy(agentSteps = list) else it }) }
    }
    val model = object : AgentModel {
      override suspend fun complete(messages: List<PromptMessage>, onText: (String) -> Unit): ModelTurn {
        val sb = StringBuilder()
        val stopFilter = StopTokenFilter()
        var cut = false
        var done: GenEvent.Done? = null
        var lastPub = 0L
        var lastPhaseAt = 0L
        promptLog.record(reply.id, messages)
        agentCalls++
        voiceStream?.startTurn()
        val stepTag = webStagePrefix ?: if (agentCalls > 1) I18n.s(R.string.chat_e04ec0, agentCalls) else ""
        act(stepTag + I18n.s(R.string.chat_8a3813))
        replyWatchdog?.prompt(messages.sumOf { TokenEstimator.message(it.content) })
        // 3.7.1 read 图片：只留最新一张、缩到识图尺寸（外部模型给原图）；看不了图的模型去掉
        val toolSeen = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.iris.localai.agent.core.ToolImages.prepare(messages, details?.supportsVision == true) { path ->
                if (ready?.model?.isRemote == true) path
                else com.iris.localai.util.io.Attachments.visionCopy(path, com.iris.localai.util.VisionPrompt.maxSide(details?.visionMaxSide ?: 0, c.settings.current.visionSide))
            }
        }
        c.engine.generate(withImages(toolSeen), sampling, Requester.CHAT, engineOwner).collect { ev ->
            when (ev) {
                is GenEvent.Piece -> {
                    GenerationMonitor.tick()
                    replyWatchdog?.output()
                    if (cut) return@collect
                    val clean = stopFilter.push(ev.text)
                    if (stopFilter.stopped) { cut = true; c.engine.cancel(engineOwner) }
                    if (clean.isNotEmpty()) {
                        timer.onText(clean)
                        sb.append(clean)
                        // A complete call: stop here, the rest would be the model inventing the result.
                        // 只有新片段可能闭合调用（含 > ) } ] ` 或换行）时才扫描整段，避免每个 token 都 O(n) 重扫。
                        if (clean.any { it in CALL_END_CHARS }) ToolCallParser.callEnd(prefix + sb)?.let { end ->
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
                    if (!cut) sb.append(stopFilter.flush())
                    done = ev
                    lastStats = ev.stats
                    runStats = runStats.plusPass(ev.stats)
                }
            }
        }
        onText(prefix + sb)
        voiceStream?.update(ThinkParser.parse(prefix + sb, expectThinking = prefix.isNotEmpty()).answer)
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
            setSteps(steps)
            fixProgressHook?.invoke(steps)
            val run = steps.lastOrNull()?.takeIf { it.status == StepStatus.RUNNING || it.status == StepStatus.ASKING }
            val t = run?.let { r -> AgentTools.byName(r.tool) }
            SystemStatus.update { it.copy(tool = t?.label ?: run?.tool, toolGroup = t?.group?.name, stepsDone = steps.count { st -> st.status == StepStatus.OK }) }
            steps.lastOrNull()?.let { st ->
                val label = AgentTools.all.firstOrNull { it.name == st.tool }?.label ?: st.tool
                when (st.status) {
                    StepStatus.ASKING -> act(I18n.s(R.string.chat_f2aede, label))
                    StepStatus.RUNNING -> act(I18n.s(R.string.chat_10df0b, label) + st.result.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty())
                    else -> {}
                }
            }
        }
        override fun onText(text: String) { _stream.value = StreamingText(reply.id, text) }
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
        // 3.7.18：只是让写/改提示词（特别是视频提示词）时，本轮直接隐藏 generate_image 工具，避免模型反复纠结要不要生图。
        if (com.iris.localai.agent.core.PromptIntent.isPromptWriting(userTextNow)) {
            tools = tools.filterNot { it.name == GenerateImageTool.name || it.name == com.iris.localai.agent.tools.GenerateVideoTool.name }
        }
        // 3.7.59：问「你能干嘛 / 有什么功能」时直接用文字介绍，本轮禁用全部工具（避免乱调 image_search 回「请上传图片」）。
        val capabilityQuestion = com.iris.localai.agent.core.PromptIntent.isCapabilityQuestion(userTextNow)
        val toolsForCapability = tools
        if (capabilityQuestion) tools = emptyList()
        // 3.7.59：用户已经发了网址/链接时，直接用 browser 打开这个网址（不再先拿去 web_search）。
        val directUrl = directUrlFor(conversation.value.messages, userTextNow)
        if (directUrl != null && !explicitSearchWanted(userTextNow)) {
            val hasBrowser = tools.any { it.name == "browser" }
            val hasWeb = tools.any { it.name == "web" }
            if (hasBrowser || hasWeb) tools = tools.filterNot { it.name == "web_search" || (hasBrowser && it.name == "web") }
        }
        val directUrlNote = if (directUrl != null) "\n\n<direct_url>\n用户已经给了网址：$directUrl\n涉及这个链接时不要把它当搜索关键词，不要调用 web_search 或搜索引擎；第一步直接 browser(action=\"open\", url=\"$directUrl\") 打开它（没有 browser 再用 web(url=\"$directUrl\")）。打开后先 browser(action=\"read\") 看真实页面；要下载 APK 就继续点 Releases / 最新版本 / .apk 链接再用 browser(action=\"download\", url=…)；如果打开的是搜索结果页，第一条明显是目标链接就立刻 browser(action=\"click\", id=编号) 点进去，绝不能只看搜索摘要就回答。\n</direct_url>" else ""
        // 3.7.6: 用户发了图片并在问出处/什么动漫/谁画的 → 第一步强制先走 image_search（不让 MCP/联网搜索抢跑）
        val visionModel = ready?.details?.supportsVision == true
        val capabilityNote = if (capabilityQuestion) capabilityBlock(toolsForCapability, visionModel) else ""
        // 3.7.48: 浏览器截图只给真正能看图的模型——本地视觉模型（挂了 mmproj）直接可以；
        // 外部模型要支持图片（或之前成功带图请求过），否则文字模型会被服务端 400（NO_VISION）。
        val remoteKey = ready?.model?.fileName
        val browserVision = visionModel && tools.any { it.name == "browser" } &&
            (remoteKey == null || !com.iris.localai.engine.remote.RemoteIds.isRemote(remoteKey) ||
                com.iris.localai.engine.remote.RemoteVision.ok(getApplication(), remoteKey))
        val imageTextOnly = userAttachments.any { it.kind == AttachmentKind.IMAGE } && ImageSearchTool.looksLikeTextTask(userTextNow)
        val imageOriginFirst = userAttachments.any { it.kind == AttachmentKind.IMAGE } &&
            !imageTextOnly && tools.any { it.name == ImageSearchTool.name } && ImageSearchTool.looksLikeOriginQuestion(userTextNow)
        val ocrDirectNote = if (!imageTextOnly) "" else if (visionModel) {
            "\n\n<must_ocr_direct>\n用户发图只是让你识别/提取/翻译图片上的文字，不是查图片出处。即使只说「翻译一下」「翻一下」「提取下文字」也要当作读图 OCR：先提取图片里的原始文字，再按用户要求翻译或回答。当前模型能直接看见图片，禁止调用 image_search、firecrawl_scrape、firecrawl_search、web_search 或任何搜索/抓取工具。\n</must_ocr_direct>"
        } else {
            "\n\n<must_ocr_direct>\n用户发图只是让你识别/提取/翻译图片上的文字，不是查图片出处。当前是纯文本模型，不能直接看见图片：App 已用内置「图片理解」把图片内容转写在本轮消息的 <image_understanding> 里。请直接依据其中的图中文字完成识别/提取/翻译；若转写不完整，可调用 read_image(prompt=\"提取并完整转写图中文字\") 重新识别。禁止调用 image_search、firecrawl_scrape、firecrawl_search、web_search 或任何搜索/抓取工具。\n</must_ocr_direct>"
        }
        val selectedSkillNames = lastUserMsg?.refs.orEmpty().filter { it.kind == TurnRefKind.SKILL }.map { it.name }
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
        val imageDirectNote = if (imgRequestNow && tools.any { it.name == GenerateImageTool.name })
            "\n\n<must_generate_image>\n用户这条消息明确要求直接生成图片，不是让你写提示词。第一步必须调用 generate_image(prompt=\"...\"" +
                (if (userAttachments.any { it.kind == com.iris.localai.data.AttachmentKind.IMAGE }) ", image=\"@attachment_path:1\"" else "") +
                ") 生图，不要只输出英文提示词或 JSON 数组。" +
                (if (userAttachments.any { it.kind == com.iris.localai.data.AttachmentKind.IMAGE }) "本轮带了图片，修改/重绘/以图生图必须把它当底图传入，不能从零文生图。" else "") +
                "\n</must_generate_image>" else ""
        // 3.7.123：用户明确要生成视频时，强提示模型直接调用 generate_video，而不是回答「我无法生成视频」或只给提示词。
        val videoDirectNote = if (videoRequestNow && tools.any { it.name == com.iris.localai.agent.tools.GenerateVideoTool.name })
            "\n\n<must_generate_video>\n用户这条消息明确要求直接生成视频（例如「生成一段 3 秒的…视频」），不是让你写提示词/关键词，也绝不能回答「我无法生成视频」。第一步必须直接调用 generate_video(prompt=\"完整的视频画面描述（主体+动作+场景+镜头+光线风格）\", duration=3) 真正生成 MP4；用户说几秒就填 duration=几秒（默认 3）。App 会自动短暂卸载聊天模型、用本机 AI 视频模型生成并保存到工作区 videos/，完成后切回聊天模型。\n</must_generate_video>" else if (videoRequestNow)
            "\n\n<must_generate_video>\n用户这条消息明确要求直接生成视频，但当前没有可用的本机视频模型（或未启用 generate_video 工具）。请如实告诉用户：请先到侧栏「AI 视频」下载 MiniMax H3（带声音）或 Wan 2.2 Turbo 5B，下载完成后在聊天里直接说「生成…视频」即可生成；不要回答「我无法生成视频」，也不要只给关键词。\n</must_generate_video>" else ""
        val goalBlock = if (goalMode) "\n\n<goal_mode>\n你正在执行 /goal 长期任务：可以并且必须执行多轮，直到 task.md / 用户要求全部完成并实际验证。每轮只做一个工具调用；不要在中途写总结、状态汇报或结束语。只有全部要求都完成、并经过实际运行/截图/检查验证后，才输出最终交付，并在最后一行单独写 [GOAL_DONE]。未完成前禁止输出 [GOAL_DONE]。\n</goal_mode>" else ""
        // 3.7.123：新建网页/HTML 任务 → App 固定拆成 6 个阶段并显示总进度；模型只负责每阶段写文件。
        val webBuild = if (goalMode || tools.isEmpty()) null else WebBuild.detect(userTextNow, c.agent.sandbox.root, tools.map { it.name }.toSet())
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
        val fixBuild = if (goalMode || webBuild != null || tools.isEmpty()) null else WebBuild.detectFix(fixInput, fixRootNow, tools.map { it.name }.toSet())
        if (webBuild != null) {
            c.agent.plans.put(convId, WebBuild.plan(webBuild, 0))
            // 进度计划由 App 维护，避免模型调用 plan 覆盖掉 6 阶段。
            tools = tools.filterNot { it.name == com.iris.localai.agent.tools.PlanTool.name }
        } else if (fixBuild != null) {
            c.agent.plans.put(convId, WebBuild.plan(fixBuild, 0))
            tools = tools.filterNot { it.name == com.iris.localai.agent.tools.PlanTool.name }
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
                    if (body.contains("网页无法打开") || body.contains("(empty page)")) return false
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
        val webBuildNote = (webBuild?.let { WebBuild.baseNote(it) } ?: fixBuild?.let { WebBuild.fixNote(it) }).orEmpty()
        val attachBlock = com.iris.localai.util.io.Attachments.agentBlock(
            userAttachments, com.iris.localai.agent.mcp.McpAttachHints.build(tools),
        ) + skillBlock + GenuiNative.turnBlock(userTextNow) + webBuildNote + (if (imageOriginFirst) "\n\n<must_use_image_search>\n用户发了图片并问的是图片本身（出处 / 动漫 / 电影 / 电视剧 / 综艺 / 明星 / 演员 / 歌手 / 人物 / 画师 / 画手 / 插画师 / 作者 / 同款 / 地点 / 商品等任何类型）：第一步直接调用 image_search()（无参数，App 会自动按问题选图库：电影/明星/演员/人物/真人优先 360/百度通用识图，动漫/插画/画师才先查 SauceNAO / trace.moe / ascii2d / IQDB）。第一步只输出 image_search() 调用，不要先写答案/猜测；在 image_search 返回之前禁止调用 firecrawl_scrape、firecrawl_search、web_search、skill、浏览器或任何其他工具，等结果返回后再回答。\n</must_use_image_search>" else "") + ocrDirectNote + visionBrowserBlock + lookupNudge(userTextNow, tools) + capabilityNote + directUrlNote + imageDirectNote + videoDirectNote + goalBlock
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
        android.util.Log.i("IrisAgent", "base: ${if (runBase0 === base) "rebuilt" else "continued"} msgs=${runBase.size} prompt~${runBase.sumOf { com.iris.localai.util.TokenEstimator.message(it.content) }}tok")
        val loop = AgentLoop(
            model = model, tools = tools,
            permissionOf = { t -> c.agent.settings.current.permission(t) },
            env = c.agent.env(convId, setOfNotNull(conversation.value.messages.lastOrNull { it.role == Role.USER }?.id, reply.id),
                // 3.7.98 性能：本地 MobiInfer 的每次工具结果都会重新 prefill，快照预算收紧到 1400 tokens（约少 30% 预填充）。
            llm = chunkLlm, chunkTokens = chunkIn, enabledTools = tools,
            outputTokens = if (mobiAgent) minOf(AgentOutput.toolTokens(ctxTokens), 1400) else AgentOutput.toolTokens(ctxTokens),
                attachments = userAttachments, selectedSkills = selectedSkillNames, vision = browserVision, userText = userTextNow),
            callbacks = callbacks, maxSteps = when {
                goalMode -> maxOf(ag.stepLimit, 60)
                webBuild != null -> 10
                fixBuild != null -> minOf(ag.stepLimit, 24)
                else -> ag.stepLimit
            },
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
            goalMode = goalMode,
            fixTask = fixBuild != null,
        )
        agentTranscript = null
        val o: AgentOutcome
        if (webBuild == null) {
            o = loop.run(runBase)
            if (fixBuild != null) {
                fixProgressHook = null
                // 3.7.128：只有真的完成「定位 → 修改(edit 成功) → 验证(browser 成功)」并且本轮正常结束，才把第 4 步收尾也标完成；
                // 模型没调任何工具、只输出了错误说明就结束时绝不能显示「计划已完成 4 步」，没有步骤就清掉计划。
                val finalStage = if (o.stop == AgentStop.DONE && fixStageNow >= 3) fixBuild.stages.size else fixStageNow
                if (finalStage > 0) c.agent.plans.put(convId, WebBuild.plan(fixBuild, finalStage))
                else c.agent.plans.clear(convId)
            }
        } else {
            // 3.7.123：6 个阶段逐个跑；只有文件真的发生变化才把进度推进到下一阶段。
            val n = webBuild.stages.size
            val root = c.agent.sandbox.root
            var lastOutcome: AgentOutcome? = null
            var failedStage = -1
            var failReason: String? = null
            for (idx in 0 until n) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val stage = webBuild.stages[idx]
                c.agent.plans.put(convId, WebBuild.plan(webBuild, idx))
                webStagePrefix = I18n.s(R.string.web_build_stage, "${idx + 1}", "$n", stage.title)
                act(webStagePrefix!!.trim().trimEnd('·', ' '))
                val before = WebBuild.fingerprint(root, webBuild.target)
                var attempt = 0
                var changed = false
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
                    changed = if (idx == 0) after != null && !after.startsWith("0:") else after != null && after != before
                    if (changed) break
                    attempt++
                    android.util.Log.w(GEN_TAG, "web build stage ${idx + 1}/$n no file change (attempt $attempt)")
                }
                if (!changed) {
                    failedStage = idx
                    failReason = "第 ${idx + 1}/$n 阶段「${stage.title}」没有把代码写进 ${webBuild.target}"
                    break
                }
                android.util.Log.i(GEN_TAG, "web build stage ${idx + 1}/$n done: ${WebBuild.fileInfo(root, webBuild.target)?.lines ?: 0} lines")
                c.agent.plans.put(convId, WebBuild.plan(webBuild, idx + 1))
            }
            webStagePrefix = null
            if (failedStage >= 0) {
                c.agent.plans.put(convId, WebBuild.plan(webBuild, failedStage))
                val msg = "网页还没生成完成：停在第 ${failedStage + 1}/$n 阶段「${webBuild.stages[failedStage].title}」，$failReason。\n" +
                    "已写入的部分保存在工作区 ${webBuild.target}；回复「继续」可以接着做。"
                o = AgentOutcome(msg, lastOutcome?.steps ?: steps, AgentStop.ERROR, failReason)
            } else {
                WebBuild.ensureClosed(root, webBuild.target)
                c.agent.plans.put(convId, WebBuild.plan(webBuild, n))
                val info = WebBuild.fileInfo(root, webBuild.target)
                val rawFinal = lastOutcome?.finalText?.trim().orEmpty()
                val tail = if (rawFinal.isNotBlank() && !AgentOutput.looksLikeContinueAsk(rawFinal) && !AgentOutput.looksLikeHtmlOrSceneCode(rawFinal)) rawFinal.takeLast(600) else ""
                val summary = buildString {
                    if (tail.isNotBlank()) append(tail).append("\n\n")
                    append("网页已按 ").append(n).append(" 个阶段完成并写入工作区：").append(webBuild.target)
                    if (info != null) append("（").append(info.lines).append(" 行 / ").append(info.bytes).append(" 字节）")
                    append("。")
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
        val finalText = (o?.finalText ?: (_stream.value?.text ?: "")).let { if (disableThinking) com.iris.localai.engine.ThinkSwitch.hideThinking(it) else it }.trim()
        val finalSteps = steps.map { st ->
            if (st.status == StepStatus.RUNNING || st.status == StepStatus.ASKING)
                st.copy(status = StepStatus.ERROR, result = if (cancelled) I18n.s(R.string.chat_829778) else I18n.s(R.string.chat_cf0a3e))
            else st
        }
        val err = failure ?: o?.error
        conversation.update { conv ->
            conv.copy(messages = conv.messages.map {
                if (it.id != reply.id) it
                else it.copy(
                    content = finalText,
                    agentSteps = finalSteps,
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
            // the agent prompt (tool list + earlier tool results) is far bigger than the
            // chat plan; measure what was really sent so the meter does not undercount.
            val sent = o?.transcript?.sumOf { TokenEstimator.message(it.content) } ?: 0
            recordUsage(convId, pl, lastStats, finalText, ready, agentPromptTokens = sent)
        }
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
private fun capabilityBlock(tools: List<AgentTool>, vision: Boolean): String {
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
    return "\n\n<capability_question>\n用户是在问你能做什么/有什么功能：直接用自然的中文口头回答（可以用简短列表），只提下面真实可用的能力，不要逐个念内部工具名，不要调用任何工具，不要要求用户上传图片。\n" +
        lines.joinToString("\n") + "\n</capability_question>"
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
