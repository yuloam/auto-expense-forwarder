package io.openbot.autoexpense.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.openbot.autoexpense.BuildConfig
import io.openbot.autoexpense.Dashboard
import io.openbot.autoexpense.ExpenseViewModel
import io.openbot.autoexpense.PermissionHealth
import io.openbot.autoexpense.R
import io.openbot.autoexpense.data.SettingsSnapshot
import io.openbot.autoexpense.webhook.webhookFeedback
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
fun ExpenseScreen(
    model: ExpenseViewModel, health: StateFlow<PermissionHealth>, refresh: () -> Unit,
    openDetails: () -> Unit, openNotificationAccess: () -> Unit, grantSms: (SettingsSnapshot) -> Unit,
    grantBattery: () -> Unit, changeRecentsPreference: (Boolean) -> Unit, grantNotifications: () -> Unit
) {
    val settings by model.settings.collectAsStateWithLifecycle()
    val dashboard by model.dashboard.collectAsStateWithLifecycle()
    val permission by health.collectAsStateWithLifecycle()
    val form by model.form.collectAsStateWithLifecycle()
    val extensions by model.extensions.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val configTarget = remember { BringIntoViewRequester() }
    val healthTarget = remember { BringIntoViewRequester() }
    val channelsTarget = remember { BringIntoViewRequester() }
    ExpenseTheme {
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 620.dp).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Header(refresh, Modifier.widthIn(max = 620.dp).fillMaxWidth())
                    Column(
                        Modifier.widthIn(max = 620.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp)
                            .testTag("expense_scroll"),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        val snapshot = settings
                        if (snapshot == null) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                        } else {
                            val latestStatus = dashboard.counters?.webhookStatus
                            Overview(snapshot, dashboard, permission, { model.retry() }) {
                                val target = when {
                                    fatalLabel(latestStatus) != null -> configTarget
                                    snapshot.filters.enabled.isEmpty() -> channelsTarget
                                    !snapshot.hasSecret -> configTarget
                                    else -> healthTarget
                                }
                                scope.launch { target.bringIntoView() }
                            }
                            Panel(Modifier.bringIntoViewRequester(configTarget)) {
                                WebhookSettings(snapshot, form, latestStatus, model::setProfile, model::submit)
                            }
                            Panel(Modifier.bringIntoViewRequester(healthTarget)) {
                                PermissionCard(
                                    snapshot, permission, dashboard.listenerBound, openDetails,
                                    openNotificationAccess, { grantSms(snapshot) }, grantBattery, grantNotifications,
                                    changeRecentsPreference, model::setRomCheck
                                )
                            }
                            Panel(Modifier.bringIntoViewRequester(channelsTarget)) {
                                PanelHeader("捕获渠道与最近记录", Glyph.Layers)
                                ChannelSettings(snapshot, model::setChannel, model::saveExtensions, extensions)
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                RecentHistory(dashboard.history, snapshot.mode) { model.retry(it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Header(refresh: () -> Unit, modifier: Modifier) {
    Row(
        modifier.padding(horizontal = 16.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Image(painterResource(R.drawable.ic_expense), contentDescription = null, modifier = Modifier.size(34.dp))
        Text("消费入账助手", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Pill("v" + BuildConfig.VERSION_NAME, Tone.BRAND)
        Box(Modifier.weight(1f))
        IconButton(onClick = refresh, modifier = Modifier.background(MaterialTheme.colorScheme.surface, CircleShape)) {
            Symbol(Glyph.Refresh, 20, MaterialTheme.colorScheme.onSurfaceVariant, "刷新体检")
        }
    }
}

@Composable
private fun Overview(
    snapshot: SettingsSnapshot, dashboard: Dashboard, health: PermissionHealth, retry: () -> Unit,
    bringIntoView: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val configured = snapshot.hasSecret && snapshot.webhookUrl.isNotBlank()
    val missing = listOf(configured, health.listenerGranted && dashboard.listenerBound, health.smsGranted).count { !it }
    val code = dashboard.counters?.webhookStatus
    val fatal = fatalLabel(code)
    val overview = when {
        code in setOf("409", "429", "503") -> OverviewStatus(
            when (code) {
                "409" -> "已暂停（409）"
                "429" -> "限流退避（429）"
                else -> "主机暂不可用（503）"
            },
            webhookFeedback(code, snapshot.mode).orEmpty(), "待补发", Tone.AMBER
        )
        fatal != null -> OverviewStatus(fatal, webhookFeedback(code, snapshot.mode).orEmpty(), "直推异常", Tone.ERROR)
        snapshot.filters.enabled.isEmpty() ->
            OverviewStatus("全部消费渠道已关闭", "点此管理捕获渠道", "已暂停", Tone.ERROR)
        missing > 0 -> OverviewStatus("还差 $missing 项配置/权限", "点此直达下方完成设置", "待完善", Tone.AMBER)
        else -> OverviewStatus("冥冥直推已就绪 · ${snapshot.mode.label}", "4 路消费自动捕获 · 攒批直达账房", "已就绪", Tone.BRAND)
    }
    Panel {
        PanelHeader("运行总览", Glyph.Activity) { Pill(overview.badge, overview.tone) }
        val banner = toneColors(overview.tone)
        val shape = RoundedCornerShape(15.dp)
        Row(
            Modifier.fillMaxWidth().clip(shape)
                .background(Brush.horizontalGradient(listOf(banner.background, lerp(banner.background, colors.surface, 0.50f))))
                .clickable(onClick = bringIntoView).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Pulse(overview.tone)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(overview.title, Modifier.testTag("overall_status"), color = banner.foreground,
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(overview.subtitle, color = banner.foreground, style = MaterialTheme.typography.bodySmall)
            }
            Symbol(Glyph.Arrow, 18, banner.foreground)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Metric("已直推", "sent_count", Glyph.Send, dashboard.counters?.sent ?: 0, Modifier.weight(1f), Tone.BRAND)
            Metric("待发送", "pending_count", Glyph.Clock, dashboard.pending.toLong(), Modifier.weight(1f),
                if (dashboard.pending > 0) Tone.AMBER else Tone.NEUTRAL)
            Metric("已拦敏感", "blocked_count", Glyph.Shield, dashboard.counters?.blocked ?: 0, Modifier.weight(1f), Tone.BLUE)
        }
        if (dashboard.staging.count > 0) {
            val first = checkNotNull(dashboard.staging.firstAt)
            val last = checkNotNull(dashboard.staging.lastAt)
            val due = snapshot.profile.dueAt(first, last)
            var remaining by remember(due) { mutableLongStateOf(((due - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)) }
            LaunchedEffect(due) {
                while (remaining > 0) {
                    delay(1_000)
                    remaining = ((due - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
                }
            }
            Row(
                Modifier.fillMaxWidth().background(colors.primaryContainer, RoundedCornerShape(12.dp)).padding(start = 9.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Symbol(Glyph.Clock, 17, colors.onPrimaryContainer)
                Text("攒批中：${dashboard.staging.count} 笔 · 预计约 $remaining 秒后合并直推",
                    Modifier.weight(1f).testTag("staging_status"), style = MaterialTheme.typography.bodySmall,
                    color = colors.onPrimaryContainer)
                TextButton(retry, Modifier.testTag("webhook_retry")) { Text("立即发送", color = colors.onPrimaryContainer) }
            }
        } else if (dashboard.pending > 0) {
            TextButton(onClick = retry, modifier = Modifier.align(Alignment.End).testTag("webhook_retry")) {
                Symbol(Glyph.Refresh, 15, colors.onTertiaryContainer)
                Text("立即补发", Modifier.padding(start = 5.dp), color = colors.onTertiaryContainer)
            }
        }
        Row(
            Modifier.fillMaxWidth().background(colors.primaryContainer, RoundedCornerShape(12.dp)).padding(9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            Symbol(Glyph.Shield, 19, colors.onPrimaryContainer)
            Text("验证码 · 动态码 · 登录 · 密码 12 词代码级硬拦截（不可关闭，原文绝不落盘）",
                color = colors.onPrimaryContainer, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private data class OverviewStatus(val title: String, val subtitle: String, val badge: String, val tone: Tone)

private fun fatalLabel(code: String?): String? = when (code) {
    "401" -> "Webhook 鉴权失败"
    "404", "410" -> "Webhook 地址无效"
    "405" -> "Webhook 请求被拒绝"
    "TEMPORARY" -> "Webhook 连接异常"
    "FAILED_RETRY_EXHAUSTED" -> "自动补发已达上限"
    "400", "413" -> "Webhook 请求格式或长度异常"
    else -> null
}

@Composable
private fun Pulse(tone: Tone) {
    val colors = toneColors(tone)
    val pulse by rememberInfiniteTransition(label = "运行状态").animateFloat(
        initialValue = 0.16f, targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(1_200), RepeatMode.Reverse), label = "状态呼吸点"
    )
    Box(Modifier.size(27.dp).background(colors.foreground.copy(alpha = pulse), CircleShape), contentAlignment = Alignment.Center) {
        Symbol(when (tone) {
            Tone.BRAND -> Glyph.Check
            Tone.ERROR -> Glyph.Alert
            else -> Glyph.Activity
        }, 16, colors.foreground)
    }
}

@Composable
private fun Metric(label: String, tag: String, icon: Glyph, value: Long, modifier: Modifier, tone: Tone) {
    val shape = RoundedCornerShape(13.dp)
    val colors = toneColors(tone)
    Column(
        modifier.background(colors.background.copy(alpha = 0.76f), shape)
            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(icon, 13, colors.foreground)
            Text(label, color = colors.foreground, style = MaterialTheme.typography.labelSmall)
        }
        Text(value.toString(), Modifier.testTag(tag), color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum", fontSize = 27.sp),
            fontWeight = FontWeight.SemiBold)
    }
}
