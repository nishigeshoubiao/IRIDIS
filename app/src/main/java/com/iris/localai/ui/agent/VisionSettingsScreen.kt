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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.iris.localai.I18n
import com.iris.localai.IrisApp
import com.iris.localai.R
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
import com.iris.localai.ui.theme.IrisDimens
import com.iris.localai.ui.theme.IrisRadius

/**
 * 3.7.37：内置「图片理解」配置页（纯文本模型识图，对应 DSH 市场的 modlens 能力）。
 * 3.7.38：支持选择本机带 mmproj 的视觉模型，纯文本模型发图时自动切换识图、完成后关闭视觉模型并恢复文本模型。
 * 也支持免费 Gemini API Key，或任意 OpenAI 兼容视觉模型（通义千问 VL、GLM、SiliconFlow、OpenRouter、自建网关等）。
 */
@Composable
fun VisionSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var baseUrl by remember { mutableStateOf(VisionConfig.baseUrl(context)) }
    var model by remember { mutableStateOf(VisionConfig.model(context)) }
    var key by remember { mutableStateOf(VisionConfig.apiKey(context)) }
    var status by remember { mutableStateOf(VisionConfig.status(context)) }
    val container = remember { (context.applicationContext as IrisApp).container }
    val allModels by container.models.models.collectAsStateWithLifecycle()
    val localVisionModels = remember(allModels) { allModels.filter { container.engine.supportsLocalVision(it) } }
    var localModel by remember { mutableStateOf(VisionConfig.localModel(context)) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    fun save(msg: String) {
        VisionConfig.save(context, baseUrl, model, key)
        status = VisionConfig.status(context)
        toast(msg)
    }

    SubpageScaffold(I18n.s(R.string.v3755_vis_title), onBack) {
        ScrollBody {
            Spacer(Modifier.height(IrisDimens.space8))
            GroupFootnote(I18n.s(R.string.v3755_vis_intro))

            SectionTitle(I18n.s(R.string.v3755_vis_status_title))
            SettingsGroup {
                SettingsRow(I18n.s(R.string.v3755_vis_engine), subtitle = status, subtitleMaxLines = 3)
                Divider()
                SettingsRow(
                    I18n.s(R.string.v3755_vis_ocr),
                    subtitle = I18n.s(if (ImageOcrHolder.available()) R.string.v3755_vis_ocr_builtin else R.string.v3755_vis_ocr_missing),
                    subtitleMaxLines = 2,
                )
            }

            SectionTitle(I18n.s(R.string.v3755_vis_local_title))
            SettingsGroup {
                CheckRow(I18n.s(R.string.v3755_vis_local_off), selected = localModel.isBlank()) {
                    localModel = ""
                    VisionConfig.setLocalModel(context, "")
                    status = VisionConfig.status(context)
                    toast(I18n.s(R.string.v3755_vis_local_off_toast))
                }
                if (localVisionModels.isEmpty()) {
                    Divider()
                    SettingsRow(
                        I18n.s(R.string.v3755_vis_local_none),
                        subtitle = I18n.s(R.string.v3755_vis_local_none_sub),
                        subtitleMaxLines = 3,
                    )
                } else {
                    localVisionModels.forEach { m ->
                        Divider()
                        CheckRow(m.displayName, selected = localModel == m.fileName) {
                            localModel = m.fileName
                            VisionConfig.setLocalModel(context, m.fileName)
                            status = VisionConfig.status(context)
                            toast(I18n.s(R.string.v3755_vis_local_selected, m.displayName))
                        }
                    }
                }
            }
            GroupFootnote(I18n.s(R.string.v3755_vis_local_note))

            SectionTitle(I18n.s(R.string.v3755_vis_ext_title))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = IrisDimens.groupGutter, vertical = IrisDimens.space4),
                horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8),
            ) {
                IrisButton(I18n.s(R.string.v3755_vis_gemini), {
                    baseUrl = VisionConfig.DEFAULT_GEMINI_URL
                    model = VisionConfig.DEFAULT_GEMINI_MODEL
                    toast(I18n.s(R.string.v3755_vis_gemini_filled))
                }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1f))
                IrisButton(I18n.s(R.string.v3755_vis_qwen), {
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
                    model = "qwen-vl-max"
                    toast(I18n.s(R.string.v3755_vis_qwen_filled))
                }, style = IrisButtonStyle.Tonal, compact = true, modifier = Modifier.weight(1f))
            }
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(IrisDimens.rowPadding), verticalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                    OutlinedTextField(
                        baseUrl, { baseUrl = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(I18n.s(R.string.v3755_vis_base_url)) },
                        placeholder = { Text(VisionConfig.DEFAULT_GEMINI_URL) },
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    OutlinedTextField(
                        model, { model = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(I18n.s(R.string.v3755_vis_model)) },
                        placeholder = { Text(VisionConfig.DEFAULT_GEMINI_MODEL) },
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    OutlinedTextField(
                        key, { key = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(I18n.s(R.string.v3755_vis_key)) },
                        visualTransformation = PasswordVisualTransformation(),
                        shape = IrisRadius.mediumShape, colors = irisTextFieldColors(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(IrisDimens.space8)) {
                        IrisButton(I18n.s(R.string.v3755_vis_save), { save(I18n.s(R.string.v3755_vis_saved)) }, modifier = Modifier.weight(1f), compact = true)
                        IrisButton(I18n.s(R.string.v3755_vis_clear), {
                            baseUrl = ""; model = ""; key = ""
                            VisionConfig.clear(context)
                            status = VisionConfig.status(context)
                            toast(I18n.s(R.string.v3755_vis_cleared))
                        }, style = IrisButtonStyle.Tonal, compact = true)
                    }
                }
            }
            GroupFootnote(I18n.s(R.string.v3755_vis_ext_note))
        }
    }
}
