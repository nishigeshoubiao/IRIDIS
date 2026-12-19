package com.iris.localai.ui.agent

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.IrisApp
import com.iris.localai.agent.vision.ImageOcrHolder
import com.iris.localai.agent.vision.VisionConfig
import com.iris.localai.ui.components.CheckRow
import com.iris.localai.ui.components.Divider
import com.iris.localai.ui.components.GroupFootnote
import com.iris.localai.ui.components.IrisButton
import com.iris.localai.ui.components.IrisButtonStyle
import com.iris.localai.ui.components.ScrollBody
import com.iris.localai.ui.components.SectionTitle
import com.iris.localai.ui.components.SettingsGroup
import com.iris.localai.ui.components.SettingsRow
import com.iris.localai.ui.components.SubpageScaffold
import com.iris.localai.ui.components.irisTextFieldColors
import com.iris.localai.ui.theme.Iris
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisRadius
import com.iris.localai.ui.theme.IrisType

/**
 * 3.7.37：内置「图片理解」配置页（纯文本模型识图，对应 DSH 市场的 modlens 能力）。
 * 3.7.38：支持选择本机带 mmproj 的视觉模型，纯文本模型发图时自动切换识图、完成后关闭视觉模型并恢复文本模型。
 * 也支持免费 Gemini API Key，或任意 OpenAI 兼容视觉模型（通义千问 VL、GLM、SiliconFlow、OpenRouter、自建网关等）。
 */
@Composable
fun VisionSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val c = Iris.colors
    var baseUrl by remember { mutableStateOf(VisionConfig.baseUrl(context)) }
    var model by remember { mutableStateOf(VisionConfig.model(context)) }
    var key by remember { mutableStateOf(VisionConfig.apiKey(context)) }
    var status by remember { mutableStateOf(VisionConfig.status(context)) }
    val container = remember { (context.applicationContext as IrisApp).container }
    val allModels by container.models.models.collectAsStateWithLifecycle()
    val localVisionModels = remember(allModels) { allModels.filter { container.engine.supportsLocalVision(it) } }
    var localModel by remember { mutableStateOf(VisionConfig.localModel(context)) }

    fun save(msg: String) {
        VisionConfig.save(context, baseUrl, model, key)
        status = VisionConfig.status(context)
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    SubpageScaffold("图片理解（纯文本模型识图）", onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            Text(
                "给纯文本模型补上识图能力：发图时会自动把图片转写成「图中文字 + 版面 + 场景/图表 + 不确定点」再交给模型回答；智能体里也可按需调用 read_image 工具细看。优先用下面选择的本地视觉模型在本机识别（识图期间才临时加载，完成后立即关闭），也可以配置外部视觉接口或离线 OCR。",
                style = IrisType.secondary, color = c.textSecondary,
                modifier = Modifier.padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space8),
            )

            SectionTitle("当前状态")
            SettingsGroup {
                SettingsRow("识图引擎", subtitle = status, subtitleMaxLines = 3)
                SettingsRow(
                    "离线 OCR",
                    subtitle = if (ImageOcrHolder.available()) "已内置（ML Kit 中文+英文，离线提取图中文字）" else "当前版本未内置离线 OCR（仅用视觉接口）",
                    subtitleMaxLines = 2,
                )
            }

            SectionTitle("本地视觉模型（自动切换，识别完关闭）")
            SettingsGroup {
                CheckRow("不使用本地视觉模型（优先用下方视觉接口 / 离线 OCR）", selected = localModel.isBlank()) {
                    localModel = ""
                    VisionConfig.setLocalModel(context, "")
                    status = VisionConfig.status(context)
                    Toast.makeText(context, "已关闭本地视觉模型", Toast.LENGTH_SHORT).show()
                }
                if (localVisionModels.isEmpty()) {
                    Divider()
                    SettingsRow(
                        "未检测到本地视觉模型",
                        subtitle = "给 GGUF 模型挂载 mmproj（例如 gemma-4 的视觉投影）并重新加载后会出现在这里",
                        subtitleMaxLines = 3,
                    )
                } else {
                    localVisionModels.forEach { m ->
                        Divider()
                        CheckRow(m.displayName, selected = localModel == m.fileName) {
                            localModel = m.fileName
                            VisionConfig.setLocalModel(context, m.fileName)
                            status = VisionConfig.status(context)
                            Toast.makeText(context, "已选择本地视觉模型：${m.displayName}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            GroupFootnote("选中后：用纯文本模型发图片时，会自动卸载当前文本模型 → 临时加载所选视觉模型识图 → 识别完成后立即关闭视觉模型释放内存 → 重新加载刚才的文本模型继续回答。会多一次模型切换耗时，识图期间请勿手动切换模型。")

            SectionTitle("外部视觉接口（可选）")
            Row(
                Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter + IrisDimens.rowPadding, vertical = IrisDimens.space6),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
            ) {
                IrisButton("Gemini（免费 Key）", {
                    baseUrl = VisionConfig.DEFAULT_GEMINI_URL
                    model = VisionConfig.DEFAULT_GEMINI_MODEL
                    Toast.makeText(context, "已填入 Gemini 地址和模型，粘贴 Key 后点保存", Toast.LENGTH_SHORT).show()
                }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1f))
                IrisButton("通义千问 VL", {
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
                    model = "qwen-vl-max"
                    Toast.makeText(context, "已填入通义千问 VL 地址和模型，粘贴 DashScope Key 后点保存", Toast.LENGTH_SHORT).show()
                }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1f))
            }
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(IrisDimens.rowPadding), verticalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                    OutlinedTextField(
                        baseUrl, { baseUrl = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("接口地址 Base URL") },
                        placeholder = { Text(VisionConfig.DEFAULT_GEMINI_URL) },
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    OutlinedTextField(
                        model, { model = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("视觉模型名") },
                        placeholder = { Text(VisionConfig.DEFAULT_GEMINI_MODEL) },
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    OutlinedTextField(
                        key, { key = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("API Key（可留空用于本地无鉴权接口）") },
                        visualTransformation = PasswordVisualTransformation(),
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                        IrisButton("保存并使用", { save("已保存图片理解配置") }, modifier = Modifier.weight(1f), compact = true)
                        IrisButton("清空", {
                            baseUrl = ""; model = ""; key = ""
                            VisionConfig.clear(context)
                            status = VisionConfig.status(context)
                            Toast.makeText(context, "已清空配置", Toast.LENGTH_SHORT).show()
                        }, style = IrisButtonStyle.Tonal, compact = true)
                    }
                }
            }
            GroupFootnote("免费 Gemini Key：打开 aistudio.google.com/apikey 获取后填上面即可（无需信用卡，识别约 5～10 秒）。任意 OpenAI 兼容的视觉模型也可以：填好 baseUrl（通常以 /v1 结尾）、模型名和 Key。没有配置视觉接口时，full 版仍可用离线 OCR 提取截图中文字。已配置的「在线模型」里如果有 VL/vision/Gemini 等视觉模型，也会自动复用。")
        }
    }
}
