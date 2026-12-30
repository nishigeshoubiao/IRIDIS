package com.iris.localai.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 3.7.192：模型预填充内存紧张时，通知聊天里的内嵌 WebView（HTML/SVG 预览、GenUI 卡片、全屏预览）
 * 主动退出组合并销毁，把 Chromium 渲染进程内存让给 NPU 预填充。预览卡片会显示可点击的占位提示，
 * 需要时点一下即可重新加载；不影响对话内容、模型和 Cookie。
 */
object WebViewMemoryGate {
    private val _generation = MutableStateFlow(0)
    val generation: StateFlow<Int> = _generation.asStateFlow()

    /** 请求释放所有内嵌预览 WebView（可在任意线程调用；Compose 在主线程响应）。 */
    fun requestInlineRelease() {
        _generation.value = _generation.value + 1
    }
}
