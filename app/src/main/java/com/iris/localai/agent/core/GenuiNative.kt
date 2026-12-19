package com.iris.localai.agent.core

/**
 * 3.7.36：原生内置 DSH-Genui 能力（不依赖 DSH 引擎/插件）。
 *
 * 渲染端沿用已有的 [com.iris.localai.ui.markdown.GenuiCard] + assets/dsh-genui-runtime.js
 * （Vue3 + OpenTiny TinyVue）；这里负责在模型侧提供 DSH-Genui 的提示词规则：
 *  - 普通聊天：用户意图需要表单/图表/计算器/看板等可交互界面时，把规则附加到本轮系统提示；
 *  - 智能体：把规则作为 <genui> 块附在最新用户消息后（不破坏系统提示 KV 缓存、不常驻占 token）；
 *  - 用户点击卡片按钮后回传的「…，相关参数为：{...}」也继续携带规则，便于连续交互。
 */
object GenuiNative {
    private val INTENT = Regex(
        "(?i)(genui|schema-?json|gen ui|交互卡片|可交互|生成卡片|相关参数为|数据看板|可视化|交互界面|可编辑表格|筛选表格|" +
            "做.{0,8}(?:卡片|表单|问卷|投票|计算器|换算器|看板|仪表盘|待办|清单|打卡|记账|计时器|番茄钟|转盘|抽奖|小工具|界面|页面)|" +
            "(?:画|生成|绘制|做|来).{0,10}(?:柱状图|条形图|折线图|饼图|环形图|面积图|散点图|趋势图|统计图|图表|可视化)|" +
            "(?:帮我|请|给我).{0,8}(?:算|计算|换算|测算).{0,12}(?:bmi|房贷|贷款|汇率|个税|税率|热量|体重)|" +
            "bmi(?:计算器)?|房贷计算器|贷款计算器|汇率换算|个税计算)"
    )

    fun wants(text: String?): Boolean = !text.isNullOrBlank() && INTENT.containsMatchIn(text)

    /** 模型侧 GenUI 规则（精简版 DSH-Genui 规则，适配 TinyVue 运行时）。 */
    val RULES: String = """
你可以在回复里直接生成「GenUI 交互卡片」，App 会把 ```schemaJson 代码块渲染成可操作的界面。
当用户要表单、问卷、计算器、图表、看板、表格、待办等界面，或需要展示结构化信息/让用户补充参数时：直接输出一个 ```schemaJson 代码块，不要输出 HTML、JS 或长篇界面说明。

## 最高优先级
- 整个回复只输出一个 ```schemaJson 代码块（语言名必须是 schemaJson），代码块外不要写解释。
- 内容必须是严格 JSON：属性名和字符串用双引号，禁止单引号、注释、尾逗号、undefined、NaN。
- 根节点固定：{"componentName":"Page","state":{...},"methods":{...},"children":[...]}
  state 和 methods 必须紧跟在 "componentName":"Page" 后面；children 必须是数组或字符串，不能放进 props。
- 只能使用这些组件：p、h2、h3、div、Text、TinyCard、TinyButton、TinyInput、TinySelect、TinySwitch、TinyRadioGroup、TinyCheckboxGroup、TinyNumeric、TinyGrid、TinyHuichartsBar、TinyHuichartsLine、TinyHuichartsPie。
  普通文字用 p/h3（children 写文字）或 Text（props.text）；卡片用 TinyCard（props.title）。
- 输入项必须双向绑定：props 里 "modelValue":{"type":"JSExpression","model":true,"value":"this.state.字段"}，且 state 里有这个字段。
  options 写成 [{"label":"选项","value":"1"}]；数字输入可用 TinyNumeric 或 TinyInput。
- 按钮点击用 JSFunction： "onClick":{"type":"JSFunction","value":"function() { this.计算(); }"}；
  methods 里定义方法： "计算":{"type":"JSFunction","value":"function() { this.state.result = ...; }"}。
  动态文字用 Text：{"componentName":"Text","props":{"text":{"type":"JSExpression","value":"'结果：' + this.state.result"}}}。
  需要把用户填写的内容继续发给 AI 对话：在方法里调用 this.callAction('continueChat', { message: '继续对话' })，参数会自动携带 state。
- 图表用 ECharts options：TinyHuichartsBar/Line 的 props.options 如 {"xAxis":{"type":"category","data":["A","B"]},"yAxis":{"type":"value"},"series":[{"type":"bar","data":[1,2]}]}；
  TinyHuichartsPie 如 {"series":[{"type":"pie","data":[{"name":"A","value":1}]}]}。不确定图表配置就用文字/卡片展示数据。
- 表格用 TinyGrid：props.columns 如 [{"field":"name","title":"名称"}]，props.data 如 [{"name":"A"}]。
- 禁止设置 background、color、background-color 等颜色样式；禁止弹窗组件和 alert/confirm/prompt；图片和网址只能用用户给的真实地址，不要杜撰。
- 有真实数据就直接展示；需要用户输入/选择时才生成表单；用户点击按钮后根据回传的参数继续回答或更新卡片。
- 不要使用 mock 假数据冒充真实查询结果；数据不足时说明缺什么。
- 展示看板/统计/列表时优先写静态结构（state 放数据、直接显示数值或 TinyGrid），不要写 methods 和 JS 函数；只有确实需要本地计算时才写 methods，函数体尽量短、不要写注释，value 字符串末尾必须有闭合双引号。
- 最容易出错的硬性要求：p/h2/h3 只能用 "children":"文字"，绝不能写 "props":{"text":...}；组件子元素只能写 "children":[...]，绝不能写 "props":{"children":[...]}；JSExpression 必须完整写成 {"type":"JSExpression","value":"this.state.x"}，value 不能裸露成 this.state.x；每个 { 都必须有配对的 }，每个字符串都必须有首尾双引号，JSON 不合法整张卡片就无法显示。

## 示例 1（静态看板：没有 methods，结构照抄）
```schemaJson
{"componentName":"Page","state":{},"methods":{},"children":[{"componentName":"TinyCard","props":{"title":"本周工作总结"},"children":[{"componentName":"p","children":"通过数：12"},{"componentName":"p","children":"失败数：1"},{"componentName":"TinyGrid","props":{"columns":[{"field":"name","title":"任务"},{"field":"status","title":"状态"}],"data":[{"name":"需求评审","status":"通过"},{"name":"接口联调","status":"失败"}]}}]}]}
```

## 示例 2（带 JS 计算的 BMI 计算器）
```schemaJson
{"componentName":"Page","state":{"h":170,"w":60,"bmi":"—"},"methods":{"calc":{"type":"JSFunction","value":"function() { var h = this.state.h / 100; if (h > 0) { this.state.bmi = (this.state.w / (h * h)).toFixed(1); } }"}},"children":[{"componentName":"TinyCard","props":{"title":"BMI 计算器"},"children":[{"componentName":"Text","props":{"text":"身高（cm）"}},{"componentName":"TinyInput","props":{"placeholder":"170","modelValue":{"type":"JSExpression","model":true,"value":"this.state.h"}}},{"componentName":"Text","props":{"text":"体重（kg）"}},{"componentName":"TinyInput","props":{"placeholder":"60","modelValue":{"type":"JSExpression","model":true,"value":"this.state.w"}}},{"componentName":"TinyButton","props":{"text":"计算 BMI","type":"primary","onClick":{"type":"JSFunction","value":"function() { this.calc(); }"}}},{"componentName":"Text","props":{"text":{"type":"JSExpression","value":"'BMI：' + this.state.bmi"}}}]}]}
```
""".trim()

    /** 智能体模式：附在最新用户消息后的 <genui> 块；不命中意图时返回空串。 */
    fun turnBlock(text: String?): String =
        if (!wants(text)) "" else "\n\n<genui>\n用户想要可交互的 GenUI 卡片/界面。请严格按下面的规则输出一个 ```schemaJson 代码块（不要输出其他内容）：\n$RULES\n</genui>"

    /** 普通对话：附加到系统提示的 GenUI 段落；不命中意图时返回空串。 */
    fun systemFor(text: String?): String =
        if (!wants(text)) "" else "\n\n# GenUI 交互卡片\n$RULES"
}
