package com.iris.localai.ui.chat

import com.iris.localai.agent.tools.Plan
import com.iris.localai.agent.tools.PlanStatus
import com.iris.localai.agent.tools.PlanStep
import java.io.File

/**
 * 3.7.123：网页/HTML 分阶段制作。
 *
 * 本地小模型一次生成整页 Three.js/HTML 时会在 8192 token 被截断，或者把整篇代码输出在聊天正文里、
 * 写完一段又问「要继续推进吗？」。这里把网页任务固定拆成分批阶段，由 App 逐批驱动模型
 * 把代码用 write/edit 写进同一个 .html；每批真的写到文件并通过 App 自动静态检查+浏览器测试后
 * 才把计划进度 +1 并进入下一批，失败留在本批修复；最后一批整合，全部通过才汇报完成。
 */
internal object WebBuild {
    data class Stage(val title: String, val focus: String)
    data class FileInfo(val lines: Int, val bytes: Long, val tail: String)
    data class Spec(val target: String, val title: String, val task: String, val stages: List<Stage> = STAGES)

    /** 每个阶段都往这一个标记前插入代码，保证文件从第 1 阶段起就是完整合法的 HTML。 */
    const val MARKER = "// __IRIDIS_NEXT_PART__"

    val STAGES: List<Stage> = listOf(
        Stage(
            "页面骨架（HTML/CSS/脚本）",
            "建立可直接打开的 HTML 最小骨架：用一次 write(path=\"目标文件\", content=\"...\") 写完整闭合的 <!DOCTYPE html> ... </html>，包含 <head><title>、<style>、<body> 和一个入口 <script>（纯 HTML/CSS/SVG 任务用普通 <script> 即可；只有用户明确要求 Three.js/3D 时才加 `import * as THREE from 'three';`，不要 CDN），并在 </script> 前单独留一行标记 `$MARKER`。" +
                "本批只搭骨架、基础容器/样式和第一批静态结构，不要一次写完整场景；这次 write 控制在 20–35 行以内（单次输出含思考只有约 1400 token，写 60 行以上会被截断）。如果骨架内容放不下，用 edit(path=\"目标文件\", old=\"$MARKER\", new=\"<补充代码>\\n$MARKER\") 插到标记前，不要用 write(append=true) 往闭合标签后追加。<script>、标记和 </body></html> 只保留一份。",
        ),
        Stage(
            "主体与场景",
            "只做核心主体与背景场景：按用户任务补第一个主对象（角色/主体图形/核心内容）以及背景/环境，用 edit(path=\"...\", old=\"$MARKER\", new=\"<本批代码>\\n$MARKER\") 插到标记前，new 末尾保留标记；每次 20–35 行，长内容分 2–4 次 edit 写完整再结束本批。" +
                "不要重复文件里已有的元素/变量/函数：已有同名 id 或 let/const/function 声明必须复用或修改原处，禁止再声明一遍。",
        ),
        Stage(
            "细节与装饰",
            "只补细节与装饰：文字标签、次要物件、纹理/颜色层次、边角装饰等；不要新建已经存在的按钮/控制栏/主体，不要重复已有 id 或 JS 顶层声明（let/const/function 同名必须复用原定义）。同样用 edit 插到 `$MARKER` 前，每次 20–35 行；已有同名元素就修改原元素，不要插入第二份。",
        ),
        Stage(
            "动画与交互",
            "只补动效与交互：动画循环、事件监听、按钮功能、音效、状态切换等。先看提示里列出的「文件已有顶层声明」：已有 paused/statusEl/animate/updateScene 等变量或函数只能修改原定义，不能再写 let/const/function 声明；已有按钮就直接给原按钮加事件，不要重写一套控制栏；引用的函数必须真实存在。用 edit 插到 `$MARKER` 前或直接 edit 原函数，每次 20–35 行。",
        ),
        Stage(
            "整合与验证（收尾）",
            "整合前几批并收尾：不要再新增功能或大改结构；先检查并修复整页的重复 let/const/function 声明、重复 id、重复 animate/UI 初始化、调用了不存在的函数、缺失的闭合标签；清理残留标记，确保页面能正常打开且无脚本错误。App 会在本批完成后自动做静态检查+浏览器测试，仍有问题会退回本批继续改，全部通过才算完成。",
        ),
    )

    /**
     * 3.7.135：识别长任务提示（几百到几千字的需求+评分细则）和 3D/微缩场景类需求；
     * 之前长度超过 2500 或没有出现「网页」就跳过 6 阶段分批制作，模型会尝试一次写完整页导致写入失败、也没有进度条。
     */
    const val MAX_TASK_CHARS = 16000
    private val WEB_TOPIC = Regex("(?is)(\\.html?\\b|<!doctype|<html|\\bhtml5?\\b|网页|页面|网站|h5|three\\.?js|webgl|web端|前端|浏览器.*(打开|运行)|小游戏|可视化|三维|3d|微缩|canvas)")
    private val CREATE_VERB = Regex("做|制作|生成|写|创建|搭建|开发|实现|设计|构建|整一|来一|搞一|克隆|仿|重做|重新做|重写|补上|加上|绘制|渲染")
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
        // 3.7.155：用户明确说「创建/做一个页面」但没点名某个已有文件时，即使工作区已有旧的 index.html，
        // 也新建一个唯一文件名走分批测试流水线，避免被旧文件挡住而退回普通智能体一次乱改。
        val explicitName = raw != null
        val freshCreate = Regex("(?i)^\\s*(?:请|帮我|给我)?\\s*(?:创建|制作|生成|写|搭建|开发|实现|设计|构建|重新做|重做|重写|从零|从头)").containsMatchIn(t)
        if (!forceNew && existing.isFile && existing.length() > 0L && !rebuild && (explicitName || !freshCreate)) return null
        val target = uniqueTarget(root, preferred)
        return Spec(target, "分批次制作 · $target", t.take(600))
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

    fun fixNote(spec: Spec): String =
        "\n\n<fix_task>\n这是修复已有网页 ${spec.target} 的任务，App 正在按 4 个阶段显示进度：定位报错 → 修改原文件 → 验证页面 → 收尾汇报。" +
            "请严格用 browser 打开页面拿带行号报错 → read(offset=报错行-15, limit=30) 看附近原文 → edit 原文件那几行（补缺失定义可用 edit(path, line=行号, new=\"...\")）；" +
            "不要新建 *_fixed.html / *_complete.html 变体，也不要整页重写；修完再用 browser 打开验证。" +
            "工具调用功能正常，不要输出「模型无法生成工具调用 / 原因：api」之类的错误说明，直接发出一个 tool 调用。" +
            "每次 edit 后必须用 browser 重开验证，直到输出里不再出现 [页面脚本错误] / [脚本错误] 才算修好。" +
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
        "\n\n<web_build>\n这是一个网页/HTML 制作任务，App 已把任务拆成 ${spec.stages.size} 个批次并按批次推进、每批单独测试：目标文件是工作区里的 ${spec.target}。" +
            "所有代码必须通过 write/edit 写进这个文件，路径必须原样使用 ${spec.target}，禁止改用其他文件名或另建 .html；禁止在聊天正文里贴代码；单次 write/edit 只写 20–35 行，太长会被截断导致失败。" +
            "第 1 批用一次 write 写完整闭合的最小骨架，后续批次都用 edit 把代码插到 `$MARKER` 标记前（不要整页覆盖）。" +
            "每批写完后 App 会自动做静态检查并用浏览器打开页面测试；通过才进入下一批，未通过会停在本批修复，不需要问用户要不要继续；最后一批负责整合与最终验证。" +
            "当前批次的具体要求见随后附加的「网页制作 · 第 N 阶段」提示。\n</web_build>"

    fun stagePrompt(
        spec: Spec,
        index: Int,
        info: FileInfo?,
        retry: Boolean,
        symbols: List<String> = emptyList(),
        previousPassed: Boolean = false,
    ): String {
        val n = spec.stages.size
        val stage = spec.stages.getOrElse(index) { spec.stages.last() }
        return buildString {
            append("【网页制作 · 第 ").append(index + 1).append("/").append(n).append(" 阶段：").append(stage.title).append("】\n")
            append("用户需求：").append(spec.task).append("\n")
            append("目标文件：").append(spec.target).append("（工作区相对路径；所有代码只写进这个文件）\n")
            append("本阶段任务：").append(stage.focus).append("\n")
            append("硬性规则：\n")
            append("1) 禁止在聊天正文里输出代码；所有代码必须通过 write/edit 工具写进 ").append(spec.target).append("；路径必须原样使用这个文件名，禁止自己换名；单次写入 20–35 行，绝对不要超过 35 行（输出上限约 1400 token，太长会被截断导致失败）。\n")
            append("2) 已有文件禁止用 write 整页覆盖（会被拒绝）；后续阶段一律用 edit 把代码插到 `").append(MARKER).append("` 标记前，new 的末尾保留这一行标记；不要用 write(append=true)。\n")
            append("3) 每次 edit 只插入/修改 20–35 行；本批要求的内容没写完就继续调用 edit，不要只写一次就输出总结结束本批；不要重复文件里已有的代码，也不要问用户「要继续吗」——App 会自动测试并推进。\n")
            if (previousPassed) append("上一批已通过 App 自动静态检查+浏览器测试，可以继续本批；不要改动或重复上一批已有的变量/函数/元素。\n")
            if (symbols.isNotEmpty()) append("文件已有顶层声明（禁止再声明同名 let/const/function）：").append(symbols.joinToString("、")).append("\n")
            if (index > 0) {
                if (info != null) {
                    append("文件现状：共 ").append(info.lines).append(" 行，末尾内容是：\n```\n").append(info.tail).append("\n```\n")
                    append("以上只作衔接参考，不要重复写这些行；看不到可 read(path=\"").append(spec.target).append("\", offset=")
                        .append((info.lines - 20).coerceAtLeast(1)).append(", limit=25)；不同位置可连续 read，不要重复读同一段。\n")
                } else {
                    append("目标文件目前不存在或为空：先 read/list 确认，再创建 ").append(spec.target).append("。\n")
                }
            }
            if (retry) {
                append("注意：上一轮没有把本阶段代码写进 ").append(spec.target).append("（文件没有变化）。这次必须立刻调用 write/edit 把代码写进文件，不要再只输出文字说明或只写计划。\n")
            }
            if (index == n - 1) {
                append("这是最后一批：只做整合修复，不要新增功能。检查重复 JS 声明/重复 id/不存在的函数/缺失闭合标签并修掉；App 会在本批结束后做最终浏览器测试，未通过会退回继续修复。\n")
            }
            append("现在只做本阶段，完成后用一句话简短说明即可。")
        }
    }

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