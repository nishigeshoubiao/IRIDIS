# Root 通道 + AI 专用虚拟屏（DSH Go 式架构）

IRIDIS 的手机操控（GUI 智能体）有三种操控方式（设置 › 智能体 › GUI 智能体 › 操控方式）：

| 模式 | 读屏 | 注入 | 屏幕 |
| --- | --- | --- | --- |
| 无障碍（默认） | AccessibilityService | 无障碍手势 / ACTION_SET_TEXT | 主屏，与用户共用 |
| Root 直控主屏 | root 辅助进程（ImageReader / UiAutomation） | InputManager.injectInputEvent（display 0） | 主屏，与用户共用 |
| Root 虚拟屏 | root 辅助进程（虚拟屏 ImageReader + 绑定该屏的 UiAutomation） | injectInputEvent + setDisplayId(虚拟屏) | **AI 专用 VirtualDisplay**，主屏不受影响 |

实现参考 [DSH Go](https://github.com/ccch1mneyyy/dsh-Go) 的 `phone/background` 方案（MIT），代码在
`app/src/main/java/com/iris/localai/agent/privileged/`。

## 1. root 辅助进程

- App 用 `su -c "CLASSPATH='<base.apk>[:split...]' exec /system/bin/app_process /system/bin com.iris.localai.agent.privileged.PrivilegedMain"`
  启动一个 uid=0 的 Android 运行时（复用 App 自己的 dex，不需要额外二进制）。
- `PrivilegedMain`：`Looper.prepareMainLooper()` → `ActivityThread.systemMain()/getSystemContext()` 拿系统 Context →
  stdout 写魔数 `IRPV` → 独立线程循环读 stdin 帧，交给 `PrivilegedCore.handle(Bundle)`，结果以帧写回。
- 协议（`PrivilegedProto.kt`）：`魔数 + 4 字节大端长度 + Parcel(Bundle)`，一次请求一次响应；
  op 有 `probe / create / launch / observe / tap / long / swipe / scroll / key / type / enter / home / destroy`。
- App 侧 `PrivilegedClient`：单例，负责拉起进程、等魔数、读帧超时、状态（STOPPED/READY/DENIED/FAILED）。

## 2. 虚拟屏（对比旧实现）

旧实现用 `settings put global overlay_display_devices`，那是系统「模拟副屏」，不能带触摸、不能保证独占、也无法编程控制。
现在（`PrivilegedCore.create`）：

1. `ImageReader.newInstance(w, h, RGBA_8888, 2)`，短边 720、另一边按手机真实宽高比推算；
2. flags = `PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | TRUSTED | OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED`（反射取常量）；
3. `DisplayManager.createVirtualDisplay("iris-ai", w, h, 320, ir.surface, flags)`；
4. 反射 `IWindowManager.setDisplayImePolicy(displayId, 2 /*HIDE*/)`，输入法不弹到主屏；
5. 关闭时 `vd.release()` + 进程退出，系统自动回收。

## 3. 在虚拟屏上启动 App

`launch`：`createDisplayContext(display)` + `PendingIntent.getActivity(..., FLAG_ONE_SHOT|FLAG_IMMUTABLE)`
配合 `ActivityOptions.launchDisplayId = displayId` 发出启动；随后轮询 `ActivityManager.getRunningTasks` 的
`RunningTaskInfo.displayId` 确认目标包名成为该屏前台。失败回落 `am start --display <id> -n <component>`。

## 4. 看屏幕

- **截图**：每次捕获换一个新 `ImageReader` 并 `vd.surface = ir.surface`（冲掉旧帧），`acquireLatestImage()` 轮询，
  按 `rowStride` 拷成 ARGB_8888 Bitmap → JPEG 80；全黑帧重试一次。主屏模式用 `UiAutomation.takeScreenshot()`。
- **控件树**（Android 14+，API 34 的 `UiAutomation(Context, IUiAutomationConnection)` 构造）：
  动态代理 `IUiAutomationConnection`，在 `connect(client)` 回调里反射调用
  `IAccessibilityManager.registerUiTestAutomationService(token, client, info, userId, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`；
  `connectWithTimeout(…, 3000)` 后 `clearCache()` + `getWindowsOnAllDisplays()` 取该 displayId 桶里的
  `TYPE_APPLICATION` 窗口根节点，序列化成嵌套 JSON 回传，App 侧 `PrivilegedGuiDevice.parseTree` 还原为 `UiNode`。
  低版本/虚拟屏取不到树时只凭截图，不影响感知。

## 5. 操作

- 触摸：`MotionEvent.obtain` + `source = SOURCE_TOUCHSCREEN`，反射 `InputEvent.setDisplayId(displayId)`，
  `InputManager.injectInputEvent(event, 2 /*WAIT_FOR_FINISH*/)`；tap=DOWN+60ms+UP，长按 650ms，swipe 分步 MOVE。
- 按键：`KeyEvent` 同样 `setDisplayId` 注入（back / home / enter / delete / 方向键…）；虚拟屏没有桌面所以禁用 home。
- 滚动：先在 UiAutomation 树里找可滚动节点对目标点 `ACTION_SCROLL_*`，失败回落 swip 手势。
- 文字：UiAutomation 找焦点/首个可编辑节点 → `ACTION_FOCUS` → `ACTION_SET_TEXT`（中文可用）→ `refresh()` 回读校验；
  密码框拒绝由 AI 输入。

## 6. 使用

设置 › 智能体 › GUI 智能体：
- 操控方式点按切换（无障碍 / Root 直控主屏 / Root 虚拟屏）；
- Root 模式先点「启用 Root 通道」，在 su 弹窗允许；
- 虚拟屏模式再点「创建虚拟屏」；之后在「高级 › 自检」可看到截图像素、元素数量与前台包名。
任务运行前 `GuiAgentRunner` 也会自动确保通道就绪，`screen` 工具照常使用。

## 7. AI 操作小窗（预览）

对应 DSH Go 的 `BackgroundPreview`：虚拟屏模式运行 GUI 任务时，主屏右上角出现可拖动的小浮窗，实时显示虚拟屏画面。

- 帧来源：root 通道的 `preview` 请求（`PrivilegedCore.preview()`），从虚拟屏现挂的 `ImageReader` 取最新一帧，缩到 360 宽 JPEG；
  App 侧 `PrivilegedClient.previewFrame()` 约 300ms 轮询一次，由 `GuiPreviewWindow` 解码显示。
- 窗口：无障碍服务在就用 `TYPE_ACCESSIBILITY_OVERLAY`（免授权）；否则在已授予「显示在其他应用上层」时用
  `TYPE_APPLICATION_OVERLAY`。标题栏可拖动，双击标题栏在 34% / 62% 宽之间切换，「×」关闭。
- 预览只读虚拟屏像素，不进入模型输入，也不影响 AI 的截图；任务结束/停止时自动关闭。
- `GuiOverlay` 状态条/确认条在无障碍未开启时也会回落到应用悬浮窗（同样需要「显示在其他应用上层」权限）。
