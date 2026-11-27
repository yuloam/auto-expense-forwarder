package io.openbot.autoexpense

import android.app.ActivityManager
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test

class ExpenseUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val args get() = InstrumentationRegistry.getArguments()

    /** Exercises the immutable v1.0 APK through its own UI for the migration fixture. */
    @Test fun configureV1UpgradeFixture() {
        waitFor("smtp_sender")
        field("smtp_sender", "123456789")
        field("smtp_code", argument("testCode"))
        field("smtp_recipient", "outlook@example.invalid")
        click("smtp_advanced")
        waitFor("smtp_host")
        field("smtp_host", "10.0.2.2")
        field("smtp_port", argument("smtpPort"))
        click("LOOPBACK")
        click("smtp_save")
        waitFor("smtp_feedback", "邮箱配置已保存")
        click("smtp_test")
        waitFor("smtp_feedback", "测试邮件已发送至 outlook@example.invalid")
        waitForSwitch("支付宝消费通知", true)
        click(ui.onNodeWithContentDescription("支付宝消费通知"))
        waitForSwitch("支付宝消费通知", false)
    }

    @Test fun testWebhook() {
        waitFor("webhook_url")
        args.getString("protocol")?.let { click(ui.onNodeWithText(it)) }
        args.getString("address")?.let { field("webhook_url", it) }
        args.getString("signingSecret")?.let { field("webhook_secret", it) }
        click("webhook_test")
        waitFor("webhook_feedback", argument("expected"))
        args.getString("overview")?.let { waitFor("overall_status", it) }
    }

    @Test fun verifyFailure() {
        waitFor("overall_status", argument("overview"))
        waitFor("webhook_feedback", argument("expected"))
    }

    @Test fun verifyDashboard() {
        for (key in listOf("sent", "pending", "blocked")) waitFor("$key" + "_count", argument(key))
        if (args.getString("checkBinding") == "true") {
            waitFor("overall_status", "冥冥直推已就绪")
            ui.onNodeWithText("已绑定").assertExists()
        }
    }

    @Test fun verifyMigratedUi() {
        waitFor("webhook_url")
        ui.onNodeWithText("未配置").assertExists()
        waitForSwitch("支付宝消费通知", false)
        waitForSwitch("从最近任务隐藏", true)
        ui.onNodeWithTag("sent_count").assertTextContains("1")
        ui.onNodeWithTag("blocked_count").assertTextContains("1")
        click(ui.onNodeWithContentDescription("支付宝消费通知"))
        waitForSwitch("支付宝消费通知", true)
    }

    @Test fun verifySecretHidden() {
        waitFor("webhook_secret")
        ui.onNodeWithTag("webhook_secret").assertTextContains("")
        ui.onNodeWithText("已加密保存（留空保持不变，输入新密钥可覆盖）").assertExists()
        ui.onNodeWithText(argument("signingSecret"), substring = true).assertDoesNotExist()
    }

    @Test fun configurePlatformNotificationFixture() {
        waitFor("webhook_url")
        click(ui.onNodeWithText("进阶补充（可选）"))
        waitFor("bank_packages")
        field("bank_packages", "com.android.shell")
        click(ui.onNodeWithText("保存补充规则"))
        ui.waitUntil(timeoutMillis = 8_000) {
            ui.onAllNodes(hasText("补充规则已保存。")).fetchSemanticsNodes().size == 1
        }
    }

    @Test fun configureMausV21() {
        waitFor("webhook_url")
        if (args.getString("checkAutoSelection") == "true") ui.onNodeWithText("OpenBot").assertIsSelected()
        val address = argument("address")
        val secret = argument("signingSecret")
        ui.runOnUiThread {
            ui.activity.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Webhook 测试", "$address/$secret"))
        }
        try {
            click(ui.onNodeWithContentDescription("一键粘贴地址"))
            waitFor("webhook_feedback", "已自动从完整地址拆出")
            ui.onNodeWithText("OpenMausBot").assertIsSelected()
            ui.onNodeWithTag("webhook_url").assertTextContains(address)
            check(ui.onNodeWithTag("webhook_secret").fetchSemanticsNode().config.contains(SemanticsProperties.Password))
            check(!ui.onNodeWithTag("webhook_url").fetchSemanticsNode().config[SemanticsProperties.EditableText].text.contains(secret))
        } finally {
            ui.runOnUiThread { ui.activity.getSystemService(ClipboardManager::class.java).clearPrimaryClip() }
        }
        click("webhook_test")
        waitFor("webhook_feedback", "测试推送已送达冥冥，未写入账本")
        ui.onNodeWithText(secret, substring = true).assertDoesNotExist()
        waitFor("sent_count", argument("sent"))
    }

    @Test fun verifyV21Defaults() {
        waitFor("webhook_url")
        ui.onNodeWithText("OpenBot").assertIsSelected()
        ui.onNodeWithText("2 分钟合批").assertIsSelected()
        ui.onNodeWithText("收到后攒满 2 分钟 · 全部通知合并直推").assertExists()
    }

    @Test fun selectProfileV21() {
        waitFor("webhook_url")
        click(ui.onNodeWithText(argument("profile")))
        ui.waitUntil(timeoutMillis = 8_000) {
            ui.onAllNodes(hasText(argument("detail"), substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun retryV21() {
        waitFor("webhook_retry")
        click("webhook_retry")
    }

    @Test fun checkStagingV21() {
        waitFor("staging_status", argument("expected"))
    }

    @Test fun checkRecentsPreference() {
        waitFor("webhook_url")
        assertRecentsPreference(argument("hidden").toBooleanStrict())
    }

    @Test fun toggleRecentsPreference() {
        waitFor("webhook_url")
        val hide = argument("hidden").toBooleanStrict()
        assertRecentsPreference(!hide)
        click(ui.onNodeWithContentDescription("从最近任务隐藏"))
        assertRecentsPreference(hide)
    }

    private fun assertRecentsPreference(hide: Boolean) {
        waitForSwitch("从最近任务隐藏", hide)
        ui.waitUntil(timeoutMillis = 8_000) {
            val activity = ui.activity
            val manager = activity.getSystemService(ActivityManager::class.java)
            val task = manager.appTasks.firstOrNull { it.taskInfo.taskId == activity.taskId }
            val flags = task?.taskInfo?.baseIntent?.flags ?: return@waitUntil false
            (flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0) == hide
        }
    }

    private fun waitForSwitch(label: String, on: Boolean) {
        val state = if (on) ToggleableState.On else ToggleableState.Off
        val matcher = hasContentDescription(label) and SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, state)
        ui.waitUntil(timeoutMillis = 10_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    private fun argument(name: String): String = requireNotNull(args.getString(name))

    private fun click(tag: String) = click(ui.onNodeWithTag(tag))

    private fun click(node: SemanticsNodeInteraction) {
        node.performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { action -> action() }
    }

    private fun field(tag: String, value: String) {
        ui.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    }

    private fun waitFor(tag: String, contains: String? = null) {
        val selector = if (contains == null) hasTestTag(tag) else hasTestTag(tag) and hasText(contains, substring = true)
        ui.waitUntil(timeoutMillis = 35_000) {
            ui.onAllNodes(selector, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
