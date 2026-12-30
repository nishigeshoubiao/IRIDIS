package com.iris.localai.util

/**
 * 3.7.190：识别「完整项目 + 额外交付命名 HTML」类任务。
 *
 * 以前 App 的网页直写/持续模式/分批提示一刀切写死「禁止另建文件 / 禁止另建第二个 HTML」，
 * 当用户明确要求完整项目结构、README/task.md，并在最后额外整合一个以作品名命名的独立 HTML 时，
 * 模型会陷入不可解冲突。这里只用于放行用户明确点名的额外交付文件，不放开无关的变体/备份 HTML。
 */
object DeliverableIntent {
    private val PROJECT_DELIVERY = Regex(
        "(?is)(完整(?:的)?项目结构|项目结构|\\bREADME\\b|task\\.md|可直接构建运行|构建.{0,8}运行|安装.{0,12}(?:启动|使用)|npm\\s+(?:install|run)|package\\.json|vite\\.config)"
    )

    private val EXTRA_NAMED_HTML = Regex(
        "(?is)(单独额外整合|额外整合|作品名命名|作品名.{0,8}命名|单独[^\\n。；;]{0,24}(?:作品名|命名)[^\\n。；;]{0,24}html|(?:额外|另外|最后)[^\\n。；;]{0,30}(?:作品名|命名)[^\\n。；;]{0,20}html|以[^\\n。；;]{1,28}命名[^\\n。；;]{0,12}html)"
    )

    /** 任务是否明确要求完整项目结构 / README / task.md 等说明与项目文件。 */
    fun wantsProjectDelivery(task: String): Boolean = PROJECT_DELIVERY.containsMatchIn(task)

    /** 任务是否明确要求最后额外交付一个以作品名命名的独立 HTML 成品。 */
    fun wantsNamedHtmlCopy(task: String): Boolean = EXTRA_NAMED_HTML.containsMatchIn(task)

    /** 是否允许创建用户明确点名的额外交付文件（文档/项目文件/最终命名 HTML 副本）。 */
    fun hasExtraDeliverables(task: String): Boolean = wantsProjectDelivery(task) || wantsNamedHtmlCopy(task)
}