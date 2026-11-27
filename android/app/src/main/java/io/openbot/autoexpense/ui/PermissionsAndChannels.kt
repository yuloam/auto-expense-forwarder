package io.openbot.autoexpense.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openbot.autoexpense.PermissionHealth
import io.openbot.autoexpense.data.HistoryEntry
import io.openbot.autoexpense.data.SettingsSnapshot
import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.webhook.webhookFeedback
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun PermissionCard(
    snapshot: SettingsSnapshot, health: PermissionHealth, bound: Boolean,
    details: () -> Unit, listener: () -> Unit, sms: () -> Unit, battery: () -> Unit, alerts: () -> Unit,
    changeRecentsPreference: (Boolean) -> Unit, romCheck: (String, Boolean) -> Unit
) {
    var showRom by rememberSaveable { mutableStateOf(false) }
    PanelHeader("权限体检与后台隐身", Glyph.Shield)
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        SwitchRow(
            "从最近任务隐藏", "切回桌面不在多任务列表显示卡片，后台监听照常运行；若需加锁可关闭此开关恢复显示。",
            Glyph.Window, Tone.BRAND, snapshot.hideFromRecents, changeRecentsPreference
        )
    }
    if (Build.VERSION.SDK_INT >= 33 && (!health.listenerGranted || !health.smsGranted)) {
        PermissionRow(
            "侧载受限设置解锁", Glyph.Lock, Tone.AMBER,
            "若系统限制授权，点应用详情右上角 ⋮，选择「允许受限设置」。", "应用详情", details
        )
        Separator()
    }
    val listenerState = when {
        !health.listenerGranted -> null
        !bound -> "待绑定"
        else -> "已绑定"
    }
    PermissionRow(
        "通知使用权", Glyph.Bell, Tone.VIOLET, "微信需开启「通知显示消息详情」，并保持微信支付通知开启。",
        "去开启", listener, listenerState, if (bound) Tone.BRAND else Tone.AMBER
    )
    Separator()
    PermissionRow(
        "短信接收权限", Glyph.Sms, Tone.BLUE, "放行「通知类短信」并保留系统的验证码保护。",
        "去授权", sms, if (health.smsGranted) "已授予" else null
    )
    Separator()
    PermissionRow(
        "忽略电池优化", Glyph.Battery, Tone.AMBER, "减少息屏后后台监听中断。",
        "设为无限制", battery, if (health.batteryExempt) "已豁免" else null
    )
    if (Build.VERSION.SDK_INT >= 33) {
        Separator()
        PermissionRow(
            "异常提醒通知", Glyph.Alert, Tone.AMBER, "直推彻底失败时发送本机提醒。",
            "去开启", alerts, if (health.notificationsAllowed) "已允许" else null
        )
    }
    Separator()
    ExpandLabel("国产手机保活提示", showRom) { showRom = !showRom }
    if (showRom) {
        for (item in listOf("电池策略设为无限制", "允许自启动和后台运行", "多任务卡片下拉加锁")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = item in snapshot.romChecks, onCheckedChange = { romCheck(item, it) })
                Text(if (item == "多任务卡片下拉加锁") "$item（若已隐藏卡片则无需加锁）" else item,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String, glyph: Glyph, tone: Tone, detail: String, actionLabel: String, action: () -> Unit,
    status: String? = null, statusTone: Tone = Tone.BRAND
) {
    Row(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconTile(glyph, tone, 34)
        RowText(title, detail, Modifier.weight(1f))
        if (status != null) {
            Pill(status, statusTone)
        } else {
            OutlinedButton(
                onClick = action, shape = CircleShape,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
            ) { Text(actionLabel, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

@Composable
private fun RowText(title: String, detail: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SwitchRow(
    title: String, detail: String, glyph: Glyph, tone: Tone, enabled: Boolean, change: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconTile(glyph, tone, 34)
        RowText(title, detail, Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = change,
            modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
private fun Separator() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun ChannelSettings(
    snapshot: SettingsSnapshot, switch: (Channel, Boolean) -> Unit,
    save: (String, String, String) -> Unit, feedback: String?
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    for (channel in Channel.entries) {
        val (icon, tone, detail) = when (channel) {
            Channel.BANK_SMS -> Triple(Glyph.Sms, Tone.BLUE, "工行 95588 · 招行 95555")
            Channel.BANK_APP -> Triple(Glyph.Bank, Tone.VIOLET, "工商银行 · 招商银行")
            Channel.WECHAT_PAY -> Triple(Glyph.Chat, Tone.BRAND,
                "同名私聊若符合支付凭证规则（如以「已支付」开头且含金额），Android 可能无法区分。可随时单独关闭微信渠道。")
            Channel.ALIPAY -> Triple(Glyph.Wallet, Tone.BLUE, "接收付款、消费与退款动账")
        }
        SwitchRow(channel.settingsLabel, detail, icon, tone, channel in snapshot.filters.enabled) { switch(channel, it) }
        Separator()
    }
    ExpandLabel("进阶补充（可选）", expanded) { expanded = !expanded }
    if (expanded) {
        val rules = snapshot.filters
        var numbers by rememberSaveable(rules.extraBankNumbers) { mutableStateOf(rules.extraBankNumbers.joinToString("\n")) }
        var packages by rememberSaveable(rules.extraBankPackages) { mutableStateOf(rules.extraBankPackages.joinToString("\n")) }
        var keywords by rememberSaveable(rules.extraKeywords) { mutableStateOf(rules.extraKeywords.joinToString("\n")) }
        Text("每行一项，也可用逗号分隔。", style = MaterialTheme.typography.bodySmall)
        FilledField("补充银行短号", numbers, { numbers = it }, "bank_numbers", singleLine = false)
        FilledField("补充银行 App 包名", packages, { packages = it }, "bank_packages", singleLine = false)
        FilledField("补充动账关键词", keywords, { keywords = it }, "bank_keywords", singleLine = false)
        TextButton(onClick = { save(numbers, packages, keywords) }) { Text("保存补充规则") }
        if (feedback != null) Text(feedback, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun RecentHistory(items: List<HistoryEntry>, mode: ProtocolMode, retry: (Long) -> Unit) {
    var showAll by rememberSaveable { mutableStateOf(false) }
    var opened by rememberSaveable { mutableStateOf<Long?>(null) }
    Text("最近直推记录", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    if (items.isEmpty()) {
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp))
                .padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            IconTile(Glyph.Receipt, Tone.BRAND, 38)
            Text("还没有捕获到消费动账", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    for (item in items.take(if (showAll) 200 else 20)) {
        val (label, tone) = when (item.status) {
            "SENT" -> "已直推" to Tone.BRAND
            "PENDING" -> when (item.error) {
                "429" -> "限流退避（429）" to Tone.AMBER
                "503" -> "主机忙碌（503）" to Tone.AMBER
                else -> "等待补发" to Tone.AMBER
            }
            "FAILED_PAUSED" -> "已暂停（409）" to Tone.AMBER
            else -> "直推失败" to Tone.ERROR
        }
        val shortTime = historyTime.format(Instant.ofEpochMilli(item.receivedAt))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .clickable { opened = if (opened == item.id) null else item.id }.padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(7.dp).background(toneColors(tone).foreground, CircleShape))
                Pill(when (item.sourceLabel) {
                    "银行消费短信" -> "银行短信"
                    "银行App动账" -> "银行App"
                    "微信支付通知" -> "微信支付"
                    "支付宝消费通知" -> "支付宝"
                    else -> item.sourceLabel
                }, tone)
                Text(shortTime, Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                Symbol(if (opened == item.id) Glyph.Chevron else Glyph.Arrow, 14, colors.onSurfaceVariant)
            }
            Text("$label · 原文 ${item.originalLength} 字", style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            if (opened == item.id) {
                webhookFeedback(item.error, mode)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (item.status.startsWith("FAILED") && item.error != "LEGACY_RETIRED") {
                    TextButton(onClick = { retry(item.id) }) { Text("手动重发") }
                }
            }
        }
    }
    if (items.size > 20) ExpandLabel("更多记录", showAll) { showAll = !showAll }
}

private val historyTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneId.of("Asia/Shanghai"))
