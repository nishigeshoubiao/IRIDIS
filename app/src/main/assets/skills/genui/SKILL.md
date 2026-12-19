---
name: genui
description: 生成可交互的 GenUI 卡片（表单/图表/计算器/看板/表格），输出 schemaJson
---
当用户需要表单、问卷、投票、计算器、图表、看板、可编辑表格、待办/计时器等可交互界面，或需要展示结构化信息、让用户补充参数时，直接在回复里输出一个 ```schemaJson 代码块。App 会自动把它渲染成可交互卡片，按钮和表单结果可以回传到对话。

严格规则：
1. 只输出一个 ```schemaJson 代码块，代码块外不要写解释；内容必须是严格 JSON（双引号、无注释、无尾逗号、无单引号）。
2. 根节点固定为 {"componentName":"Page","state":{...},"methods":{...},"children":[...]}；state、methods 紧跟 componentName 后；children 必须是数组或字符串，不能放进 props。
3. 只能用这些组件：p、h2、h3、div、Text、TinyCard、TinyButton、TinyInput、TinySelect、TinySwitch、TinyRadioGroup、TinyCheckboxGroup、TinyNumeric、TinyGrid、TinyHuichartsBar、TinyHuichartsLine、TinyHuichartsPie。
4. 输入项必须双向绑定： "modelValue":{"type":"JSExpression","model":true,"value":"this.state.字段"}，且 state 里有同名字段。
5. 按钮事件写法： "onClick":{"type":"JSFunction","value":"function() { this.方法(); }"}，方法放在 methods 里；需要把参数继续发给对话时在方法中调用 this.callAction('continueChat', { message: '继续对话' })。
6. 动态文本用 {"componentName":"Text","props":{"text":{"type":"JSExpression","value":"'结果：' + this.state.result"}}}；不要用 children 表达式。
7. 图表组件用 ECharts options（TinyHuichartsBar/Line：xAxis、yAxis、series；TinyHuichartsPie：series[0].data）；表格用 TinyGrid（columns + data）。
8. 禁止颜色样式（background/color/background-color）、弹窗组件、alert/confirm/prompt；不要杜撰图片地址和网址；不要用假数据冒充真实结果；看板/统计/列表优先静态展示，不要写 JS 函数；确实需要计算时函数体要短、不要写注释，value 字符串末尾必须有闭合双引号。
9. 最容易出错：p/h2/h3 只能写 "children":"文字"（不能写 props.text）；子元素只能写 "children":[...]（不能写 props.children）；JSExpression 必须完整写成 {"type":"JSExpression","value":"this.state.x"}；每个 { } 和 " 都必须成对闭合。

示例 1（静态看板，无 methods）：
```schemaJson
{"componentName":"Page","state":{},"methods":{},"children":[{"componentName":"TinyCard","props":{"title":"本周工作总结"},"children":[{"componentName":"p","children":"通过数：12"},{"componentName":"p","children":"失败数：1"},{"componentName":"TinyGrid","props":{"columns":[{"field":"name","title":"任务"},{"field":"status","title":"状态"}],"data":[{"name":"需求评审","status":"通过"},{"name":"接口联调","status":"失败"}]}}]}]}
```
示例 2（带计算）：
```schemaJson
{"componentName":"Page","state":{"h":170,"w":60,"bmi":"—"},"methods":{"calc":{"type":"JSFunction","value":"function() { var h = this.state.h / 100; if (h > 0) { this.state.bmi = (this.state.w / (h * h)).toFixed(1); } }"}},"children":[{"componentName":"TinyCard","props":{"title":"BMI 计算器"},"children":[{"componentName":"Text","props":{"text":"身高（cm）"}},{"componentName":"TinyInput","props":{"placeholder":"170","modelValue":{"type":"JSExpression","model":true,"value":"this.state.h"}}},{"componentName":"Text","props":{"text":"体重（kg）"}},{"componentName":"TinyInput","props":{"placeholder":"60","modelValue":{"type":"JSExpression","model":true,"value":"this.state.w"}}},{"componentName":"TinyButton","props":{"text":"计算 BMI","type":"primary","onClick":{"type":"JSFunction","value":"function() { this.calc(); }"}}},{"componentName":"Text","props":{"text":{"type":"JSExpression","value":"'BMI：' + this.state.bmi"}}}]}]}
```
