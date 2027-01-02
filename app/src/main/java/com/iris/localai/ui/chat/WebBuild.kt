package com.iris.localai.ui.chat

import com.iris.localai.agent.tools.Plan
import com.iris.localai.agent.tools.PlanStatus
import com.iris.localai.agent.tools.PlanStep
import com.iris.localai.ui.markdown.ThreeAssets
import com.iris.localai.util.DeliverableIntent
import java.io.File

/**
 * 3.7.123：网页/HTML 分阶段制作。
 * 3.7.180：3D/网页任务从 6 阶段精简为 3 个「始终可运行」的阶段，第 1 阶段就必须写出可见画面和
 * 渲染循环，避免前面几批只写空场景导致黑屏；同时减少一半工具轮次和预填充开销。
 *
 * 本地小模型一次生成整页 Three.js/HTML 时会在 8192 token 被截断，所以仍保留阶段拆分，但不再按
 * 骨架/主体/物件/配饰/灯光机械切碎，而是按「可运行最小场景 → 主体与细节 → 灯光动效与验证」推进。
 */
internal object WebBuild {
    data class Stage(val title: String, val focus: String)
    data class FileInfo(val lines: Int, val bytes: Long, val tail: String)
    data class Spec(
        val target: String,
        val title: String,
        val task: String,
        val stages: List<Stage> = STAGES,
        val singleShot: Boolean = false,
        val startStage: Int = 0,
        /** 3.7.190：用户明确要求完整项目结构 / README / task.md，允许写这些说明与项目文件。 */
        val projectDelivery: Boolean = false,
        /** 3.7.190：用户明确要求最后额外交付一个以作品名命名的独立 HTML 成品副本。 */
        val extraNamedHtml: Boolean = false,
        /** 3.7.193：用户明确说「继续/在原有文件上继续做」，目标绑定到工作区已有 HTML，不另建 index-2。 */
        val continuation: Boolean = false,
    )

    /** 每个阶段都往这一个标记前插入代码，保证文件从第 1 阶段起就是完整合法的 HTML。 */
    const val MARKER = "// __IRIDIS_NEXT_PART__"

    val STAGES: List<Stage> = listOf(
        Stage(
            "可运行最小场景（含渲染循环）",
            "写出可直接打开的最小可运行页面：用一次 write(path=\"目标文件\", content=\"...\") 写完整闭合的 <!DOCTYPE html> ... </html>（含 <head>/<style>/<body>/<script type=\"module\">）。" +
                "Three.js/3D 页面必须包含：import * as THREE from 'three';（不要在 module 里写 CDN 长链接；在 <head> 最前面放一个 <script type=\"importmap\">，把 three 映射到 https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.js、three/addons/ 映射到 https://cdn.jsdelivr.net/npm/three@0.170.0/examples/jsm/）、renderer（WebGLRenderer + setSize + 挂到 body）、scene、camera（position + lookAt 对准场景）、基础灯光、至少一个可见 Mesh（地面/盒子等，不能是空场景）、const updaters = []; 以及完整的 requestAnimationFrame 渲染循环（循环里调用 renderer.render(scene, camera)）和 resize 处理；在渲染循环定义前单独留一行标记 `$MARKER`，后续阶段只往这里插代码。不要下载 UMD 或降级旧版 Three.js，App 收尾会自动把原文件整理为外部浏览器可直接打开的版本。" +
                "普通网页/2D 页面则替换为可见主体内容、样式和主循环/交互绑定，同样要求本阶段结束即可打开看到内容。" +
                "本阶段结束时页面打开就必须有画面、不是黑屏/空白，不能把 animate() 或 renderer.render() 留到后面阶段。" +
                "写入时按完整函数、完整结构块组织，不要按行数把代码硬切成碎片；一次写不下就继续用 write/edit 续写或插到标记前补齐，直到最小页面完整可运行。若输出被截断，App 会自动保存已完整的行并提示用 write(path=…, append=true, content=…) 续写（append=true 写在 content 前面）；按提示补齐剩余内容，且 import、<script>、</script></body></html> 只保留一份。",
        ),
        Stage(
            "主体场景与细节",
            "只扩展主体内容：例如场景地面/道路、建筑或店铺主体、墙体、屋顶、门窗，以及主要物件（货架、饮料柜、便当区、收银台、冰柜、角色或页面核心内容区块）。" +
                "统一用 edit(path=\"目标文件\", old=\"$MARKER\", new=\"<本阶段代码>\\n$MARKER\") 插到标记前，new 的末尾保留标记；按完整函数/完整结构块写入，内容多就分多次 edit 把本阶段写完整再结束本阶段；若被截断则按提示自动续写。" +
                "复用第 1 阶段的 scene/camera/updaters，需要动的对象用 updaters.push((t)=>{...}) 注册；不要重复文件里已有的代码，不要整页覆盖，保证每个 edit 后页面仍可运行。",
        ),
        Stage(
            "灯光氛围、动效与浏览器验证",
            "只做灯光、氛围、动效和最终验证：例如灯光系统、霓虹招牌、雨滴/雨夜粒子、地面反光、招牌闪烁、开关门、红绿灯变化、交互等；仍用 edit(path=\"目标文件\", old=\"$MARKER\", new=\"<代码>\\n$MARKER\") 插到标记前，动画用 updaters.push((t)=>{...}) 注册。" +
                "写完立即用 browser(action=\"open\", url=\"目标文件\") 验证：如果返回 [页面脚本错误]/[脚本错误]/黑屏/空白/无法打开，先 read(path=\"目标文件\", offset=报错行-15, limit=30) 看上下文，再用 edit(path=\"目标文件\", old=\"报错原文\", new=\"修正代码\") 最小修复并重新 open；直到无脚本错误、画布/页面有可见画面才汇报完成，不要只写文字或编造成功。" +
                "文件末尾必须闭合 </script></body></html>。",
        ),
    )

    /** 3.7.166：简单单文件 SVG / 2D 动画一次成稿，不再强套多阶段分批。 */
    val SINGLE_STAGES: List<Stage> = listOf(
        Stage("完整生成页面（HTML/SVG/动画）", "一次写出完整可打开的 HTML 和 SVG 构图，不拆批次。"),
        Stage("浏览器验证（只验证一次）", "写完后用 browser 打开目标文件验证一次，有错只做最小修复。"),
    )

    /**
     * 3.7.135：识别长任务提示（几百到几千字的需求+评分细则）和 3D/微缩场景类需求；
     * 之前长度超过 2500 或没有出现「网页」就跳过阶段式制作，模型会尝试一次写完整页导致写入失败、也没有进度条。
     */
    const val MAX_TASK_CHARS = 16000
    private val WEB_TOPIC = Regex("(?is)(\\.html?\\b|<!doctype|<html|\\bhtml5?\\b|网页|页面|网站|h5|three\\.?js|webgl|web端|前端|浏览器.*(打开|运行)|小游戏|可视化|三维|3d|微缩|canvas|\\bsvg\\b|2d\\s*动画|二维动画|矢量动画|\\bvite\\b)")
    private val SVG_2D_TOPIC = Regex("(?is)(\\bsvg\\b|2d\\s*动画|二维动画|矢量动画|矢量图)")
    private val COMPLEX_3D_TOPIC = Regex("(?is)(three\\.?js|webgl|\\b3d\\b|三维|微缩场景|游戏引擎)")

    /** 简单单文件 SVG/2D 动画（没有 Three.js/3D/WebGL 需求）→ 一次性完整写入，最后只验证一次。 */
    fun isSimpleSvg(task: String): Boolean = SVG_2D_TOPIC.containsMatchIn(task) && !COMPLEX_3D_TOPIC.containsMatchIn(task)

    /** 3.7.180：任务是否要求 3D/WebGL 页面（决定第 1 阶段是否必须校验渲染循环）。 */
    fun needsRunnable3d(task: String): Boolean = COMPLEX_3D_TOPIC.containsMatchIn(task)

    /** 3.7.180：第 1 阶段完成后必须已经能看到画面：3D 页面要有渲染循环、render() 调用和可见对象。 */
    fun hasRunnableSkeleton(root: File, target: String, task: String): Boolean {
        val f = resolve(root, target)
        if (!f.isFile) return false
        val text = runCatching { f.readText() }.getOrNull() ?: return false
        if (!text.contains("</html", ignoreCase = true)) return false
        if (!needsRunnable3d(task)) return true
        val js = text.substringAfter("<script", "").lowercase()
        val hasLoop = js.contains("requestanimationframe") || js.contains("setanimationloop")
        val hasRender = Regex("\\.render\\s*\\(").containsMatchIn(js)
        val hasVisible = Regex("\\bnew\\s+(three\\.)?(mesh|instancedmesh|points|sprite|line)\\b").containsMatchIn(js)
        return hasLoop && hasRender && hasVisible
    }
    private val CREATE_VERB = Regex("做|制作|生成|写|创建|搭建|开发|实现|设计|构建|初始化|建立|搭一个|搭个|做一个|做个|写一个|写个|整一|来一|搞一|克隆|仿|重做|重新做|重写|补上|加上|绘制|渲染")
    private val EDIT_ONLY = Regex("^\\s*(帮我|请|给我)?\\s*(修改|修复|改一下|改下|改一改|优化|调整|完善|补全|修正|更新|继续)")
    private val FILE_NAME = Regex("(?i)([A-Za-z0-9_\\-\\u4e00-\\u9fa5][A-Za-z0-9_\\-./\\u4e00-\\u9fa5]{0,60}\\.html?)")
    private val REBUILD = Regex("(?i)(重做|重新做|重写|重新写|重新生成|新建|全新|全新任务|从零|从头|重新搭|重新开始|不能用已有|不能用已有的文件|不能使用已有|不使用已有|不用已有|remake|rewrite)")

    /** 3.7.135：内置技能「分批次开发」是否被选中（也兼容脚本/英文别名）。 */
    fun isBatchSkillSelected(names: List<String>): Boolean =
        names.any { n -> n.contains("分批次", true) || n.contains("分批", true) || n.equals("batch-build", true) || n.contains("batch", true) }

    /**
     * 识别“新建网页/HTML”任务；修改已有页面的请求返回 null，交给普通智能体用 edit 修。
     * 需要 write + edit 工具，且当前工作区可用。
     */
    fun detect(userText: String, root: File, toolNames: Set<String>, forceNew: Boolean = false): Spec? {
        val t = userText.trim()
        if (t.isEmpty() || t.length > MAX_TASK_CHARS) return null
        if ("write" !in toolNames || "edit" !in toolNames) return null
        if (!WEB_TOPIC.containsMatchIn(t)) return null
        if (EDIT_ONLY.containsMatchIn(t)) return null
        if (!CREATE_VERB.containsMatchIn(t)) return null
        if (Regex("(?i)^\\s*(what|why|how|html是什么|网页是什么)").containsMatchIn(t)) return null
        val raw = FILE_NAME.find(t)?.groupValues?.getOrNull(1)
            ?.replace('\\', '/')?.trim('/')?.substringAfterLast('/')
            ?.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5.]"), "_")
            ?.takeIf { it.length >= 5 && it.contains('.') }
        val preferred = raw?.let { if (it.endsWith(".htm", true)) it else if (it.endsWith(".html", true)) it else "$it.html" } ?: "index.html"
        // 3.7.127：目标文件已存在且内容非空时，除非用户明确说重做/重写/新建/全新任务，否则这是「改/补已有页面」而不是新建；
        // 3.7.135：选中「分批次开发」技能时 forceNew=true，总是新建一个干净的 unique 目标文件，避免复用旧坏文件。
        val existing = File(root, preferred)
        val rebuild = REBUILD.containsMatchIn(t)
        // 3.7.181：「初始化 Vite/Three.js 项目」即使工作区已有 index.html 也视为新任务，新建干净目标文件。
        val initNew = Regex("(?i)(初始化|新建项目|全新项目|从零开始)").containsMatchIn(t)
        val single = isSimpleSvg(t)
        // 3.7.166：简单 SVG/2D 请求总是新建干净的 unique 目标（index-2.html…），不因已有 index.html 就误判成“修改旧页”。
        if (!forceNew && !single && !initNew && existing.isFile && existing.length() > 0L && !rebuild) return null
        val target = uniqueTarget(root, preferred)
        return Spec(
            target = target,
            title = if (single) "一次成稿 · $target" else "3 阶段制作 · $target",
            task = t.take(600),
            stages = if (single) SINGLE_STAGES else STAGES,
            singleShot = single,
            projectDelivery = DeliverableIntent.wantsProjectDelivery(t),
            extraNamedHtml = DeliverableIntent.wantsNamedHtmlCopy(t),
        )
    }

    /** 3.7.193：用户要求沿用已有文件继续（而不是重做/另起新文件）时的识别。 */
    private val CONTINUE_EXISTING = Regex("(?i)(继续|接着|接着做|接着改|接着修|原有文件|原文件|现有文件|原来那个|原来文件|当前文件|这个文件|在原来|不要重头|别重头|不要重新做|别重新做|不要重做|别重做|不用重做|不用重新)")
    private val NEW_START_VERB = Regex("(?i)(重做|重新做|重新生成|从头开始|从零|新建|全新|重头开始|重头做|重置)")
    private val NEGATED_NEW = Regex("(?i)(不要|别|不用|无需)(重新做|重做|从头开始|重新生成|重建|重头开始|重头做)")

    /**
     * 3.7.193：续做时把目标明确绑定到工作区里真实存在的 HTML 文件。
     * 之前用户第一句「全新任务/不能用已有文件」会让 App 选 index-2.html，后面用户改口
     * 「继续/在原有文件上继续做」时，模型仍拿到旧的 index-2.html 目标，而工作区只有 index.html，
     * 于是反复犹豫、只读不写。这里优先用当前消息点名的文件，其次历史中最后一个存在的 HTML，
     * 最后用最近修改的 HTML，并标记 continuation 让提示词要求直接 edit 原文件。
     */
    fun continueSpec(userText: String, historyText: String, root: File, toolNames: Set<String>): Spec? {
        val t = userText.trim()
        if (t.isEmpty() || t.length > MAX_TASK_CHARS) return null
        if ("write" !in toolNames || "edit" !in toolNames) return null
        if (!CONTINUE_EXISTING.containsMatchIn(t)) return null
        val cleaned = NEGATED_NEW.replace(t, "")
        if (NEW_START_VERB.containsMatchIn(cleaned)) return null
        val combined = t + "\n" + historyText
        if (!WEB_TOPIC.containsMatchIn(combined)) return null
        fun isHtml(f: File) = f.isFile && f.length() > 0L && (f.name.endsWith(".html", true) || f.name.endsWith(".htm", true))
        fun pick(text: String): File? {
            val names = FILE_NAME.findAll(text).map {
                it.groupValues[1].replace('\\', '/').trim('/').substringAfterLast('/')
            }.toList()
            for (n in names.reversed()) {
                val f = File(root, n)
                if (isHtml(f)) return f
            }
            return null
        }
        val targetFile = pick(t) ?: pick(historyText) ?: root.listFiles().orEmpty()
            .filter { isHtml(it) }.maxByOrNull { it.lastModified() } ?: return null
        val single = isSimpleSvg(combined)
        return Spec(
            target = targetFile.name,
            title = "继续完善 · ${targetFile.name}",
            task = combined.take(600),
            stages = if (single) SINGLE_STAGES else STAGES,
            singleShot = single,
            projectDelivery = DeliverableIntent.wantsProjectDelivery(combined),
            extraNamedHtml = DeliverableIntent.wantsNamedHtmlCopy(combined),
            continuation = true,
        )
    }

    /**
     * 3.7.181：用户只说「继续」时，若原任务其实是 3D/网页制作（例如旧版被误拆成 7 批的 Vite+Three.js），
     * 不再恢复旧分批计划，改回 3 个可运行阶段。已有可运行页面就从第 2 阶段接着做，否则新建干净目标。
     */
    fun resumeSpec(task: String, root: File, toolNames: Set<String>, planText: String = ""): Spec? {
        val t = task.trim()
        if (t.isEmpty() || t.length > MAX_TASK_CHARS) return null
        if ("write" !in toolNames || "edit" !in toolNames) return null
        val combined = t + "\n" + planText
        if (!WEB_TOPIC.containsMatchIn(combined)) return null
        val rawName = FILE_NAME.find(combined)?.groupValues?.getOrNull(1)
            ?.replace('\\', '/')?.trim('/')?.substringAfterLast('/')
            ?.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5.]"), "_")
            ?.takeIf { it.length >= 5 && it.contains('.') }
        val preferred = rawName?.let { if (it.endsWith(".htm", true)) it else if (it.endsWith(".html", true)) it else "$it.html" }
            ?: root.listFiles().orEmpty().filter { it.isFile && (it.name.endsWith(".html", true) || it.name.endsWith(".htm", true)) }
                .maxByOrNull { it.lastModified() }?.name ?: "index.html"
        val single = isSimpleSvg(t)
        val existing = File(root, preferred)
        val runnableExisting = !single && existing.isFile && existing.length() > 0L && hasRunnableSkeleton(root, preferred, t)
        val target = if (runnableExisting) preferred else uniqueTarget(root, preferred)
        return Spec(
            target = target,
            title = if (single) "一次成稿 · $target" else "3 阶段制作 · $target",
            task = t.take(600),
            stages = if (single) SINGLE_STAGES else STAGES,
            singleShot = single,
            startStage = if (runnableExisting) 1 else 0,
            projectDelivery = DeliverableIntent.wantsProjectDelivery(combined),
            extraNamedHtml = DeliverableIntent.wantsNamedHtmlCopy(combined),
        )
    }

    /** 3.7.127：修复已有网页任务的 4 阶段进度（只用于界面进度条/驱动提示，不改动模型原有的修错流程）。 */
    val FIX_STAGES: List<Stage> = listOf(
        Stage("定位报错（browser + read）", "用 browser 打开已有页面拿到带行号的报错，再 read 报错行附近 30 行确认原文。"),
        Stage("修改原文件（edit）", "只用 edit(path, old, new) 改报错那几行，或 edit(path, line=N, new=\"...\") 在报错行前插入缺失定义；禁止新建变体文件或整页重写。"),
        Stage("验证页面（browser）", "修完用 browser 重新打开目标页面，确认脚本错误消失、画面正常。"),
        Stage("收尾汇报", "确认真实结果后简短汇报修了什么；如果仍有报错，按报错行继续 edit。"),
    )
    private val FIX_VERB = Regex("(?i)(修复|修一下|修好|修错|修改|改一下|改下|改一改|改错|修正|优化|调整|完善|补全|补上|加上|插入|添加|更新|报错|错误|黑屏|打不开|脚本错误|not defined|is not a function|fix)")
    private val SCRIPT_ERROR = Regex("(?i)(报错|错误|黑屏|打不开|脚本错误|not defined|is not a function|exception|error)")

    /**
     * 识别“修复已有网页/HTML”的任务：要求工作区里真的存在目标 .html，且用户说了修复/报错类意图。
     * 新建网页仍由 [detect] 处理；两者都为 null 时走普通智能体任务。
     */
    fun detectFix(userText: String, root: File, toolNames: Set<String>): Spec? {
        val t = userText.trim()
        if (t.isEmpty() || t.length > MAX_TASK_CHARS) return null
        if ("edit" !in toolNames) return null
        if (!FIX_VERB.containsMatchIn(t)) return null
        fun nonEmptyHtml(f: File): Boolean = f.isFile && f.length() > 0L && (f.name.endsWith(".html", true) || f.name.endsWith(".htm", true))
        val rawName = FILE_NAME.find(t)?.value?.trim('"', '\'', '`')?.substringAfterLast('/')
        val candidate = if (rawName != null) {
            File(root, rawName).takeIf { nonEmptyHtml(it) } ?: return null
        } else {
            if (!WEB_TOPIC.containsMatchIn(t) && !(SCRIPT_ERROR.containsMatchIn(t) && root.listFiles().orEmpty().count { nonEmptyHtml(it) } == 1)) return null
            val htmls = root.listFiles().orEmpty().filter { nonEmptyHtml(it) }.sortedByDescending { it.lastModified() }
            htmls.firstOrNull() ?: return null
        }
        return Spec(candidate.name, "修复网页 · ${candidate.name}", t.take(600), FIX_STAGES)
    }

    /**
     * 3.7.184：默认（未选「分批次开发」技能）网页/3D 制作不自动分批、不显示阶段计划，
     * 直接作为一个完整任务交给智能体：写完整页面 → 截断续写 → 浏览器验证 → 按报错最小修复。
     */
    fun directNote(spec: Spec): String = buildString {
        val extraDeliverable = spec.projectDelivery || spec.extraNamedHtml
        if (spec.continuation) {
            append("\n\n<web_direct>\n这是继续修改已有网页的任务，目标文件是工作区里已经存在的 ${spec.target}。")
            append("用户明确要求继续/在原有文件上做，不要重新开始、不要重写整页、不要另建 ${spec.target} 的副本，也不要改成 index-2.html 或其它新文件名；之前对话里出现过的其它目标文件名一律作废，以 ${spec.target} 为准。")
            append("先按需要只 read 修改点或报错行附近 30–80 行，不要反复整文件重读；确认后直接用 edit(path=\"${spec.target}\", old=…, new=…) 或按行号用 edit(path=\"${spec.target}\", fromLine=起始行, toLine=结束行, new=新代码) 改动这个文件（line=行号 只在第 N 行前插入，不会替换原行）。")
            if (extraDeliverable) {
                append("\n用户额外要求的 task.md、README 说明和以作品名命名的唯一 HTML 成品副本仍按原要求补齐；主页面 ${spec.target} 必须保留，不能拿副本替代。")
            }
            append("修改后用 browser(action=\"open\", url=\"${spec.target}\") 验证；如果页面已经是完整可运行版本且没有真实报错，只验证一次就收尾，不要反复重开/截图。")
            append("验证记录、README、task.md 只能写本轮工具真实返回的结果：browser 返回空页、无标题、截图全黑/只有网格、截图失败或无法打开时，禁止写「验证通过/渲染正常/多机位检查无穿模」，应如实说明未验证或继续定位真实错误。\n</web_direct>")
            return@buildString
        }
        append("\n\n<web_direct>\n这是一个网页/HTML 制作任务，目标文件是工作区里的 ${spec.target}。")
        if (extraDeliverable) {
            append("本轮没有启用「分批次开发」技能，但这是一个明确包含额外交付文件的项目任务：不要自动拆成阶段计划，也不要只写骨架后停下等用户确认；先写完整主页面并验证，再补齐用户要求的项目文档和最终成品副本。")
            append("主页面代码必须写进 ${spec.target}，路径原样使用，不要用其它 HTML 替代它，也不要在聊天正文贴整页代码；按完整函数/完整结构块组织，一次写不下就继续 edit/续写，输出截断时按工具提示用 write(path=\"${spec.target}\", append=true, content=\"剩余内容\") 补齐到 </html>（append=true 必须写在 content 前面）。")
            append("\n<web_project>\n用户明确要求的额外交付文件允许并且必须创建，不算违规另建文件：\n")
            if (spec.projectDelivery) {
                append("- 完整项目结构/说明文档：创建 README.md（写清安装、启动、使用方式）、任务点名的 task.md，以及用户明确要求的项目说明/配置/源码文件；说明文件不能代替主页面，主页面仍要能直接用浏览器打开并验证。\n")
            }
            if (spec.extraNamedHtml) {
                append("- 最终作品名 HTML：主页面完成并验证通过后，自行起一个简洁的作品名（不要问用户），允许并且必须用 write 新建唯一一个「<作品名>.html」作为最终独立成品副本（自包含、从 <!DOCTYPE html> 到 </html> 完整闭合、内容与最终主页面一致）。必须保留 ${spec.target}，不能删除或拿副本替代主页面；除这一个最终命名副本外，不要另建其它骨架/备份/变体 HTML。若之后又修改了主页面，用 read/edit 同步更新这个最终副本，不要整页重写它。\n")
                append("- 最终命名副本写完后也要调用 browser(action=\"open\", url=\"<作品名>.html\") 验证页面能打开、无脚本错误、有可见画面。\n")
            }
            append("- 收尾前逐项核对用户点名的交付文件（task.md、README、最终作品名 HTML 等）都真实存在且已写入内容；缺哪个就用 write 补哪个，不要提前结束。\n</web_project>\n")
        } else {
            append("本轮没有启用「分批次开发」技能：不要自动拆批，不要调用 plan 工具创建阶段计划，也不要只写骨架后等用户确认——直接开始写完整页面。")
            append("所有代码只写进 ${spec.target}，路径原样使用，禁止另建文件或在聊天正文贴整页代码；按完整函数/完整结构块组织，一次写不下就继续 edit/续写，输出截断时按工具提示用 write(path=\"${spec.target}\", append=true, content=\"剩余内容\") 补齐到 </html>（append=true 必须写在 content 前面）。")
        }
        if (isSimpleSvg(spec.task)) {
            append("这是 SVG/2D 页面：一次性写出完整 <svg> 构图和动画，不要引入 Three.js。")
        } else {
            append("Three.js/3D 页面必须从第一版就包含可见对象、scene/camera/灯光和 requestAnimationFrame + renderer.render 渲染循环与 resize 处理，不能把渲染循环留到以后；普通网页要有完整可见内容，打开不能是黑屏/空白。")
        }
        append("主页面写完后必须调用 browser(action=\"open\", url=\"${spec.target}\") 实际打开验证；若返回 [页面脚本错误]/黑屏/空白/网页无法打开，先用 read 看报错行附近内容，再用 edit 最小修复并重新打开，直到无错误、页面有可见画面。")
        append("验证结论必须来自本轮真实工具结果：browser 返回空页、无标题、截图全黑/只有网格或截图失败时，不能当成验证通过，也不能在 README/task.md 写「验证通过/渲染正常/多机位检查无穿模」，应如实说明未验证或继续定位真实错误。README 若写运行方式，不要声称缺少 importmap 的裸模块 HTML 能在普通浏览器直接双击运行。")
        append("HTML 结构必须干净：importmap 只能有一个且位于所有 <script type=\"module\"> 之前的 <head> 内；禁止在文件末尾再追加测试用 importmap、TEST/TEST RENDER OK 的 module 脚本或第二组 import；Three.js 只需一组主 module 脚本。importmap 必须指向公网 CDN（https://cdn.jsdelivr.net/npm/three@0.170.0/...），不要写 https://iridis.local 地址，不要下载 UMD/classic 旧版 Three.js。App 收尾会自动整理原文件，但不要依赖它掩盖脚本错误。")
        append(if (extraDeliverable) " 然后继续完成上面的额外交付文件并逐项核对，全部完成后再用一两句话汇报，不要问用户要不要继续。\n</web_direct>" else " 验证通过后用一两句话汇报完成，不要问用户要不要继续。\n</web_direct>")
    }

    fun fixNote(spec: Spec): String =
        "\n\n<fix_task>\n这是修复已有网页 ${spec.target} 的任务：按「定位报错 → 修改原文件 → 验证页面 → 收尾汇报」的顺序直接修好，不要自动拆批或创建阶段计划。" +
            "请严格用 browser 打开页面拿带行号报错 → read(offset=报错行-15, limit=30) 看附近原文 → edit 原文件那几行（替换已有行用 edit(path, fromLine=A, toLine=B, new=\"新代码\")；只在某行前插入才用 edit(path, line=行号, new=\"...\")，line 不会替换原行）；" +
            "不要新建 *_fixed.html / *_complete.html 变体，也不要整页重写；修完再用 browser 打开验证。" +
            "工具调用功能正常，不要输出「模型无法生成工具调用 / 原因：api」之类的错误说明，直接发出一个 tool 调用。" +
            "每次 edit 后必须用 browser 重开验证，直到输出里不再出现 [页面脚本错误] / [脚本错误] 才算修好。" +
            "如果报错是 Failed to resolve module specifier \"three\" 且 importmap 在文件末尾/有多个 importmap 或 TEST 调试脚本：把 importmap 移到 <head> 且放在所有 module 脚本之前（只留一个），删除末尾追加的测试 importmap/TEST module 脚本，再重新 open 验证。" +
            "若报错是 Unexpected token '<' 且源码里出现脚本内部又有一个 <!DOCTYPE html> 或重复的 <script>/import，说明文件被重复粘贴：先用 read(offset=起始行-5, limit=30) 找到重复段起止行，再用 edit(path=\"${spec.target}\", fromLine=起始行, toLine=结束行, new=\"\") 按行号删掉重复整段（不需要抄 old；只留开头一个 <!DOCTYPE html> 和一组 import），不要继续往脚本里加 const 常量。\n</fix_task>"

    private fun uniqueTarget(root: File, preferred: String): String {
        fun free(name: String): Boolean {
            val f = File(root, name)
            return !f.exists() || (f.isFile && f.length() == 0L)
        }
        if (free(preferred)) return preferred
        val dot = preferred.lastIndexOf('.')
        val base = if (dot > 0) preferred.substring(0, dot) else preferred
        val ext = if (dot > 0) preferred.substring(dot) else ".html"
        for (i in 2..99) {
            val c = "$base-$i$ext"
            if (free(c)) return c
        }
        return "$base-${System.currentTimeMillis() % 100000}$ext"
    }

    /** 计划快照：当前阶段 DOING，之前 DONE，之后 TODO；current >= stages.size 表示全部 DONE。 */
    fun plan(spec: Spec, current: Int): Plan {
        val n = spec.stages.size
        val allDone = current >= n
        val steps = spec.stages.mapIndexed { i, s ->
            PlanStep(
                text = s.title,
                status = when {
                    allDone || i < current -> PlanStatus.DONE
                    i == current -> PlanStatus.DOING
                    else -> PlanStatus.TODO
                },
            )
        }
        return Plan(title = spec.title, steps = steps, updatedAt = System.currentTimeMillis())
    }

    fun baseNote(spec: Spec): String =
        if (spec.singleShot) {
            "\n\n<web_build_single>\n这是一个单文件 SVG/2D 页面制作任务，目标文件是工作区里的 ${spec.target}。" +
                "App 不强制拆批次或每批测试，而是让你按完整函数/结构块把完整页面写进这个文件。" +
                "必须用 write/ edit 写进 ${spec.target}，路径原样使用，禁止另建文件或在聊天正文里贴整页代码。" +
                "写完后只用 browser 打开验证一次；具体见随后附加的「网页制作 · 一次成稿」提示。\n</web_build_single>"
        } else {
            "\n\n<web_build>\n这是一个网页/HTML 制作任务，App 已把任务拆成 ${spec.stages.size} 个批次（阶段）并按批次推进并显示进度条：目标文件是工作区里的 ${spec.target}。" +
                "所有代码必须通过 write/edit 写进这个文件，路径必须原样使用 ${spec.target}，禁止改用其他文件名或另建 .html；禁止在聊天正文里贴代码；写入按完整函数、完整结构块组织，不要按行数硬切，截断后按提示自动续写。" +
                "第 1 阶段用一次 write 写完整闭合的「可运行最小页面」：必须包含可见对象、动画/渲染循环（Three.js 页面需 requestAnimationFrame + renderer.render）和 `$MARKER` 标记，打开不能是黑屏/空白；后续阶段都用 edit 把代码插到 `$MARKER` 标记前（不要整页覆盖），每个阶段写完后 App 会自动进入下一阶段并推进总进度，不需要问用户要不要继续。" +
                "当前阶段的具体要求见随后附加的「网页制作 · 第 N 阶段」提示。\n</web_build>"
        }

    /** 3.7.166：简单 SVG/2D 页面一次成稿提示：一次写完，最后只验证一次。 */
    fun singlePrompt(spec: Spec, info: FileInfo?, retry: Boolean): String = buildString {
        append("【网页制作 · 一次成稿】\n")
        append("用户需求：").append(spec.task).append("\n")
        append("目标文件：").append(spec.target).append("（工作区相对路径；所有代码只写进这个文件）\n")
        append("做法：直接一次性写完整页面，不要拆成 5 批，不要只写骨架，不要每写一段就调用 browser 测试。\n")
        append("硬性要求：\n")
        append("1) 第一次就调用 write(path=\"").append(spec.target).append("\", content=\"...\") 写出完整 HTML：从 <!DOCTYPE html> 到 </html>，包含 <head>、<style>、完整 <svg> 和动画脚本/CSS；纯 SVG 任务不要引入 Three.js，也不要写 <script type=\"module\"> 的 Three.js 骨架（用户明确要求 Three.js 才用）。\n")
        append("2) 先统一规划整幅画面坐标再写：viewBox 例如 0 0 800 500 或 0 0 1440 810；背景（天空渐变、太阳/云、远山、草地、道路/路面装饰）完整；自行车（两个轮子、车架、车把、车座、牙盘/脚踏、链条）完整；鹈鹕（身体、长颈、头、眼睛、长喙和喉囊、翅膀、尾巴、两条腿和脚）完整。\n")
        append("3) 构图必须正确：鹈鹕身体坐在车座上（不能悬空在自行车上方）；两条腿从身体下方伸到脚踏并接触踏板；车轮落在道路上，车把在车头。动画用 CSS @keyframes 或 JS requestAnimationFrame：车轮旋转、脚踏/腿部蹬踏、身体轻微起伏、背景/云移动。\n")
        append("4) 如果单次输出被截断（工具提示 content 已保存到某行，或要求 continue with append=true），立刻调用 write(path=\"").append(spec.target).append("\", append=true, content=\"剩余内容\") 从断点续写，直到文件末尾出现 </html>；append=true 必须写在 content 前面（否则 content 太长被截断时 append 会丢失，调用会被当成整页覆盖而失败）；不要重新写整页，不要新建另一个 .html，禁止用不带 append 的 write 覆盖已有文件。\n")
        append("5) 文件闭合后只做一次浏览器验证：调用 browser(action=\"open\", url=\"").append(spec.target).append("\")。如果返回 [页面脚本错误]/[脚本错误]/网页无法打开，按报错行 read 附近 30 行再用 edit 最小修复，修完再 open 一次；纯 SVG 页面快照出现 [矢量图] 即表示有图形，不是空页，不要反复重开。\n")
        append("6) 验证后确认没有脚本错误再结束，用一两句话汇报完成；不要问用户「要不要继续」，不要输出大段代码到聊天正文。\n")
        if (info != null && info.lines > 0) {
            append("文件现状：已有 ").append(info.lines).append(" 行；如果它还没写完，继续补全而不是从头重写。\n")
            if (info.tail.isNotBlank()) append("末尾内容（只作衔接，不要重复整页）：\n<existing_tail>\n").append(info.tail).append("\n</existing_tail>\n")
        }
        if (retry) {
            append("注意：上一轮没有把目标文件写出来。这次第一步必须直接调用 write 写完整 HTML，不能再只输出文字说明或空计划。\n")
        }
        append("现在开始写完整页面。")
    }

    /** 一次成稿的 HTML 是否已经写到闭合标签（避免只写半页就被当成完成）。 */
    fun looksComplete(root: File, target: String): Boolean {
        val f = resolve(root, target)
        if (!f.isFile) return false
        val text = runCatching { f.readText() }.getOrNull() ?: return false
        if (!text.contains("</html", ignoreCase = true)) return false
        if (Regex("(?is)<svg[\\s>]").containsMatchIn(text) && !text.contains("</svg>", ignoreCase = true)) return false
        return true
    }

    /** 文件被截断或没写完时，用全新的续写提示让模型只补剩余部分（带当前行数和末尾片段，避免重新整页生成）。 */
    fun singleContinuePrompt(spec: Spec, info: FileInfo? = null): String = buildString {
        append("【网页制作 · 补齐文件】\n")
        append("目标文件 ").append(spec.target).append(" 已经存在")
        if (info != null) append("（当前 ").append(info.lines).append(" 行 / ").append(info.bytes).append(" 字节）")
        append("，但还没写完（缺少 </html 或 </svg>）。\n")
        append("这是你本次任务刚创建的文件，不是旧项目文件；现在只能从文件末尾继续追加，禁止整页重写，禁止新建另一个文件。\n")
        append("你下一次工具调用必须是：write(path=\"").append(spec.target)
            .append("\", append=true, content=\"只写第 ").append(((info?.lines ?: 0) + 1))
            .append(" 行开始的剩余代码，包含所有还没写的元素和 </svg></body></html> 闭合标签\")\n")
        append("硬性要求：\n")
        append("1) 必须带 append=true，并且 append=true 必须写在 content 前面；不带 append=true 的 write 会被直接丢弃，append 写在 content 后面在长输出被截断时也会丢失。\n")
        append("2) content 只放文件末尾之后的新增内容，绝对不要重复写已有的 <!DOCTYPE html>、<head>、<body> 和前面已经写好的 SVG/脚本。\n")
        if (info != null && info.tail.isNotBlank()) {
            append("3) 文件末尾最后几行（只作衔接参考，不要重复写）：\n<existing_tail>\n").append(info.tail).append("\n</existing_tail>\n")
        } else {
            append("3) 接着文件末尾继续写，直到闭合标签完整。\n")
        }
        append("4) 补齐后直接用 browser(action=\"open\", url=\"").append(spec.target).append("\") 验证一次；不要在聊天正文贴代码。\n")
        append("现在立刻调用 write（append=true 写在 content 前面），只输出剩余代码。")
    }

    /** 写完后由 App 补的一轮验证提示（只打开一次；有错最小修正）。 */
    fun singleVerifyPrompt(spec: Spec): String =
        "【网页制作 · 收尾验证】\n目标文件已生成：${spec.target}。现在只做一次浏览器验证：调用 browser(action=\"open\", url=\"${spec.target}\")。\n" +
            "如果返回 [页面脚本错误]/[脚本错误]/网页无法打开，按报错行 read 附近 30 行，再用 edit(path=\"${spec.target}\", old=报错原文, new=修正代码) 只改报错处，修复后重新 open 一次。\n" +
            "如果出现 [矢量图] 或 [画布] 或页面内容正常，说明页面已加载，不要因为文字快照少而反复重写；确认没有脚本错误后用一两句话汇报完成，不要反问要不要继续。"

    /** 3.7.167：一次成稿的生成回合里，模型写完文件后直接开始 browser 检查时，提前识别「已进入第 2 步验证」。 */
    fun browserStarted(steps: List<com.iris.localai.agent.core.AgentStep>, target: String): Boolean {
        val lastEdit = steps.indexOfLast {
            it.status == com.iris.localai.agent.core.StepStatus.OK && it.tool in setOf("write", "write_file", "edit", "edit_file")
        }
        if (lastEdit < 0) return false
        return steps.drop(lastEdit + 1).any {
            it.tool == "browser" && it.args.contains(target, ignoreCase = true) &&
                it.status in setOf(com.iris.localai.agent.core.StepStatus.RUNNING, com.iris.localai.agent.core.StepStatus.OK, com.iris.localai.agent.core.StepStatus.ERROR)
        }
    }

    /** 3.7.195：检查目标 HTML 原文件是否仍有末尾 importmap / TEST 调试脚本等结构问题。 */
    fun htmlStructureIssue(root: File, target: String): String? {
        val ext = target.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("html", "htm", "xhtml")) return null
        val f = File(root, target.trimStart('/'))
        if (!f.isFile) return null
        val html = runCatching { f.readText() }.getOrNull() ?: return null
        return ThreeAssets.structureIssue(html)
    }

    /** 判断最近一次写入/编辑之后，是否已经用 browser 干净地打开过目标文件。 */
    fun isBrowserVerified(steps: List<com.iris.localai.agent.core.AgentStep>, target: String): Boolean {
        val lastEdit = steps.indexOfLast {
            it.status == com.iris.localai.agent.core.StepStatus.OK && it.tool in setOf("write", "write_file", "edit", "edit_file")
        }
        val lastBrowser = steps.indexOfLast {
            it.tool == "browser" && it.args.contains(target, ignoreCase = true) &&
                it.status == com.iris.localai.agent.core.StepStatus.OK
        }
        if (lastBrowser < 0) return false
        if (lastEdit > lastBrowser) return false
        val body = steps[lastBrowser].detail.ifBlank { steps[lastBrowser].result }
        if (body.contains("[页面脚本错误]") || body.contains("[脚本错误]") || body.contains("网页无法打开") ||
            body.contains("Failed to resolve module specifier") || body.contains("验证未通过")) return false
        val renderedFrames = Regex("真实画布显示[\\s\\S]{0,80}已渲染\\s*[1-9]\\d*\\s*帧").containsMatchIn(body) ||
            Regex("已渲染\\s*[1-9]\\d*\\s*帧").containsMatchIn(body)
        if (body.contains("(empty page)") && !body.contains("[矢量图]") && !body.contains("[画布]") && !renderedFrames) return false
        return true
    }

    fun stagePrompt(spec: Spec, index: Int, info: FileInfo?, retry: Boolean): String {
        val n = spec.stages.size
        val stage = spec.stages.getOrElse(index) { spec.stages.last() }
        return buildString {
            append("【网页制作 · 第 ").append(index + 1).append("/").append(n).append(" 阶段：").append(stage.title).append("】\n")
            append("用户需求：").append(spec.task).append("\n")
            append("目标文件：").append(spec.target).append("（工作区相对路径；所有代码只写进这个文件）\n")
            append("本阶段任务：").append(stage.focus).append("\n")
            append("硬性规则：\n")
            append("1) 禁止在聊天正文里输出代码；所有代码必须通过 write/edit 工具写进 ").append(spec.target).append("；路径必须原样使用这个文件名，禁止自己换名；按完整函数、完整结构块写入，不要按行数硬切；输出被截断时 App 会自动保存完整行并提示续写。\n")
            append("2) 已有文件禁止用 write 整页覆盖（会被拒绝）；后续阶段一律用 edit 把代码插到 `").append(MARKER).append("` 标记前，new 的末尾保留这一行标记；不要用 write(append=true)。\n")
            append("3) 每次 edit 只在标记前插入完整函数或完整结构块；本阶段要求的内容没写完就继续调用 edit 或按提示续写，不要只写一次就输出总结结束本阶段；不要重复文件里已有的代码，也不要问用户「要继续吗」——App 会自动推进下一阶段。\n")
            if (index > 0) {
                if (info != null) {
                    append("文件现状：共 ").append(info.lines).append(" 行，末尾内容是：\n```\n").append(info.tail).append("\n```\n")
                    append("以上只作衔接参考，不要重复写这些行；看不到可 read(path=\"").append(spec.target).append("\", offset=")
                        .append((info.lines - 20).coerceAtLeast(1)).append(", limit=25)。\n")
                } else {
                    append("目标文件目前不存在或为空：先 read/list 确认，再创建 ").append(spec.target).append("。\n")
                }
            }
            if (retry) {
                if (index == 0) {
                    append("注意：上一轮没有写出完整可运行页面（缺少渲染循环/可见对象或 HTML 未闭合，打开会黑屏/空白）。这次必须先用 write 写闭合页面，并用 edit 插到 `").append(MARKER).append("` 前补齐 requestAnimationFrame 循环、renderer.render(scene, camera) 和至少一个可见 Mesh；不要只输出文字说明或计划。\n")
                } else {
                    append("注意：上一轮没有把本阶段代码写进 ").append(spec.target).append("（文件没有变化）。这次必须立刻调用 write/edit 把代码写进文件，不要再只输出文字说明或只写计划。\n")
                }
            }
            if (index == 0) {
                append("硬性要求：本阶段结束时文件必须是完整可打开的：包含 `").append(MARKER).append("` 标记、renderer/scene/camera/灯光/至少一个可见 Mesh，以及 requestAnimationFrame + renderer.render 渲染循环；不能只有空场景，也不能等后续阶段再加 animate()。\n")
            }
            if (index == n - 1) {
                append("如果文件末尾缺少 </script>、</body> 或 </html>，先补齐再用 browser 打开检查；不要只说「已完成」。\n")
            }
            append("现在只做本阶段，完成后用一句话简短说明即可。")
        }
    }

    /** 3.7.180：多阶段收尾若还没通过浏览器验证，再给一轮只做验证/最小修复的机会。 */
    fun verifyPrompt(spec: Spec): String =
        "【网页制作 · 最终验证】\n目标文件已写入：${spec.target}。现在不要新增功能，只做浏览器验证：调用 browser(action=\"open\", url=\"${spec.target}\")。\n" +
            "如果返回 [页面脚本错误]/[脚本错误]/黑屏/空白/无法打开，按报错行 read(path=\"${spec.target}\", offset=报错行-15, limit=30) 看上下文，再用 edit(path=\"${spec.target}\", old=\"报错原文\", new=\"修正代码\") 只改报错附近，修完重新 open 一次。\n" +
            "如果返回 [画布] / [矢量图] 或页面内容正常，且没有脚本错误，就用一两句话汇报完成；不要说我无法确认画面，不要反问要不要继续。"

    fun resolve(root: File, target: String): File = File(root, target)

    fun fileInfo(root: File, target: String): FileInfo? {
        val f = resolve(root, target)
        if (!f.isFile) return null
        val text = runCatching { f.readText() }.getOrNull() ?: return null
        val lines = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1
        val tail = text.lines().filter { it.isNotBlank() }.takeLast(16).joinToString("\n").takeLast(1400)
        return FileInfo(lines, f.length(), tail)
    }

    /** 文件内容指纹；null = 文件不存在。用于判断这一阶段是否真的写入了内容。 */
    fun fingerprint(root: File, target: String): String? {
        val f = resolve(root, target)
        if (!f.isFile) return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        return "${bytes.size}:${bytes.contentHashCode()}"
    }

    /** 兜底：阶段全部完成后，若模型忘了闭合标签则补上，避免页面黑屏。 */
    fun ensureClosed(root: File, target: String): Boolean {
        val f = resolve(root, target)
        if (!f.isFile) return false
        var text = runCatching { f.readText() }.getOrNull() ?: return false
        val before = text
        val openScript = text.contains("<script", ignoreCase = true) && !text.contains("</script>", ignoreCase = true)
        if (openScript) {
            text = text.trimEnd() + "\n</script>\n</body>\n</html>\n"
        } else if (!text.contains("</html", ignoreCase = true)) {
            text = text.trimEnd() + "\n</body>\n</html>\n"
        } else if (!text.contains("</body", ignoreCase = true)) {
            val i = text.lastIndexOf("</html", ignoreCase = true)
            if (i >= 0) text = text.substring(0, i) + "</body>\n" + text.substring(i)
        }
        if (text == before) return false
        return runCatching { f.writeText(text); true }.getOrDefault(false)
    }
}