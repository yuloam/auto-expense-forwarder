package io.openbot.autoexpense.ui

import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.openbot.autoexpense.BuildConfig
import io.openbot.autoexpense.FormStatus
import io.openbot.autoexpense.data.SettingsSnapshot
import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.webhook.WebhookEndpoint
import io.openbot.autoexpense.webhook.webhookFeedback

@Composable
internal fun WebhookSettings(
    snapshot: SettingsSnapshot, form: FormStatus, latestStatus: String?,
    selectProfile: (BatchProfile) -> Unit, submit: (String, String, ProtocolMode, Boolean) -> Unit
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var address by remember(snapshot.webhookUrl) { mutableStateOf(snapshot.webhookUrl) }
    var mode by remember(snapshot.mode) { mutableStateOf(snapshot.mode) }
    var splitNotice by remember { mutableStateOf(false) }
    var secret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    LaunchedEffect(form.savedRevision) {
        if (form.savedRevision != 0) {
            secret = ""
            showSecret = false
            splitNotice = false
        }
    }

    fun updateAddress(value: String) {
        val split = WebhookEndpoint.split(value.trim(), BuildConfig.DEBUG)
        if (split != null) {
            mode = ProtocolMode.OPENMAUSBOT
            address = split.address
            secret = split.secret
            showSecret = false
            splitNotice = true
        } else {
            if (!WebhookEndpoint.hasMausPath(value.trim()) ||
                WebhookEndpoint.valid(value.trim(), BuildConfig.DEBUG, ProtocolMode.OPENMAUSBOT)) {
                address = value
            }
            splitNotice = false
        }
    }

    PanelHeader("冥冥直推配置", Glyph.Send) {
        if (snapshot.hasSecret) Pill("已保存", Tone.BRAND) else Pill("未配置")
    }
    Segments(ProtocolMode.entries, mode, { it.label }, !form.busy) {
        if (it != mode) {
            mode = it
            address = if (it == snapshot.mode) snapshot.webhookUrl else ""
            secret = ""
            showSecret = false
            splitNotice = false
        }
    }
    Segments(BatchProfile.entries, snapshot.profile, {
        when (it) {
            BatchProfile.STANDARD -> "2 分钟合批"
            BatchProfile.LONG -> "长攒 5 分钟"
            BatchProfile.IMMEDIATE -> "立即直推"
        }
    }, !form.busy, selectProfile)
    Text(
        when (snapshot.profile) {
            BatchProfile.STANDARD -> "收到后攒满 2 分钟 · 全部通知合并直推"
            BatchProfile.LONG -> "静默 ${snapshot.profile.idleMs / 1000} 秒合并 · 最多攒 ${snapshot.profile.maxMs / 60_000} 分钟"
            BatchProfile.IMMEDIATE -> "每笔捕获后立即发送"
        },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    FilledField(
        title = "Webhook 地址", value = address, onChange = ::updateAddress, tag = "webhook_url",
        hint = "粘贴冥冥 Webhook 地址（https://…）", icon = Glyph.Link,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        enabled = !form.busy,
        end = {
            IconButton(onClick = {
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).text?.toString()?.let { updateAddress(it.trim()) }
                }
            }, enabled = !form.busy) {
                Symbol(Glyph.Paste, 19, MaterialTheme.colorScheme.onSurfaceVariant, "一键粘贴地址")
            }
        }
    )
    val keyLabel = if (mode == ProtocolMode.OPENMAUSBOT) "Bearer 密钥" else "签名密钥"
    FilledField(
        title = keyLabel, value = secret, onChange = { secret = it }, tag = "webhook_secret",
        hint = if (snapshot.hasSecret && mode == snapshot.mode) "已加密保存（留空保持不变，输入新密钥可覆盖）" else "粘贴 Webhook 密钥",
        icon = Glyph.Key, keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        transformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
        enabled = !form.busy,
        end = {
            IconButton(onClick = { showSecret = !showSecret }, enabled = secret.isNotEmpty() && !form.busy) {
                Symbol(if (showSecret) Glyph.EyeOff else Glyph.Eye, 19, MaterialTheme.colorScheme.onSurfaceVariant,
                    if (showSecret) "隐藏密钥" else "显示密钥")
            }
        }
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { focus.clearFocus(); submit(address, secret, mode, false) },
            modifier = Modifier.weight(0.9f).testTag("webhook_save"), enabled = !form.busy, shape = CircleShape,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onPrimaryContainer)
        ) { Text("保存配置", fontWeight = FontWeight.SemiBold) }
        Button(
            onClick = { focus.clearFocus(); submit(address, secret, mode, true) },
            modifier = Modifier.weight(1.25f).testTag("webhook_test"), enabled = !form.busy, shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onPrimaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (form.busy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                else Symbol(Glyph.Send, 15, MaterialTheme.colorScheme.onPrimary)
                Text("发一笔测试推送", fontWeight = FontWeight.SemiBold)
            }
        }
    }
    val queueFeedback = webhookFeedback(latestStatus, snapshot.mode)
    when {
        snapshot.secretLost -> Feedback("Webhook 密钥已失效，请重新输入后保存", Tone.ERROR)
        form.message != null -> Feedback(
            form.message, if (form.waiting) Tone.AMBER else if (form.error) Tone.ERROR else Tone.BRAND
        )
        splitNotice -> Feedback("已自动从完整地址拆出接口地址与 Bearer 密钥，点「保存配置」加密保存", Tone.BRAND)
        queueFeedback != null -> Feedback(queueFeedback, if (latestStatus in setOf("409", "429", "503")) Tone.AMBER else Tone.ERROR)
    }
}

@Composable
private fun <T> Segments(options: List<T>, selected: T, label: (T) -> String, enabled: Boolean, select: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().selectableGroup()
            .background(colors.surfaceVariant, CircleShape).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        for (option in options) {
            val active = option == selected
            Text(
                label(option), modifier = Modifier.weight(1f).clip(CircleShape)
                    .background(if (active) colors.primaryContainer else Color.Transparent)
                    .selectable(selected = active, enabled = enabled, role = Role.RadioButton) { select(option) }
                    .padding(vertical = 9.dp, horizontal = 3.dp),
                color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium
            )
        }
    }
}

@Composable
private fun Feedback(message: String, tone: Tone) {
    val colors = toneColors(tone)
    Row(
        Modifier.fillMaxWidth().background(colors.background, RoundedCornerShape(12.dp)).padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Symbol(if (tone == Tone.BRAND) Glyph.Check else Glyph.Alert, 17, colors.foreground)
        Text(message, Modifier.weight(1f).testTag("webhook_feedback"),
            style = MaterialTheme.typography.bodySmall, color = colors.foreground)
    }
}

@Composable
internal fun FilledField(
    title: String, value: String, onChange: (String) -> Unit, tag: String, hint: String = "",
    icon: Glyph? = null, keyboard: KeyboardOptions = KeyboardOptions.Default, enabled: Boolean = true,
    transformation: VisualTransformation = VisualTransformation.None, singleLine: Boolean = true,
    end: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        TextField(
            value = value, onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().testTag(tag),
            placeholder = if (hint.isEmpty()) null else {
                { Text(hint, color = colors.onSurfaceVariant, style = TextStyle(fontSize = 11.sp, lineHeight = 15.sp)) }
            },
            leadingIcon = icon?.let { { Symbol(it, 18, colors.onSurfaceVariant) } },
            trailingIcon = end, textStyle = MaterialTheme.typography.bodySmall,
            keyboardOptions = keyboard, visualTransformation = transformation, enabled = enabled,
            singleLine = singleLine, shape = RoundedCornerShape(14.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = colors.surfaceVariant, unfocusedContainerColor = colors.surfaceVariant,
                disabledContainerColor = colors.surfaceVariant, focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent
            )
        )
    }
}
