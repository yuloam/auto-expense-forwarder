"""Verify v2.0 end to end on the project's dedicated API 34 emulator."""
from __future__ import annotations

import argparse
import base64
from contextlib import closing
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import secrets
import shlex
import sqlite3
import subprocess
import tempfile
import time

from fake_smtp import SmtpSink
from fake_webhook import Request, WebhookSink
from run_e2e import APP, RUNNER, PROJECT, Device as LegacyDevice, serve, stop, wait_until

LISTENER = APP + "/.capture.ExpenseNotificationListener"
DATASTORE = "files/datastore/expense_settings.preferences_pb"
PORT = 15045
SERIAL = "emulator-5562"
AVD = "AutoExpense_API34"

SMS = "您尾号5983卡11月26日12:30工商银行支出(消费)41.01元，余额1000.00元。"
SMS_BLOCKED = "正在支付100元，验证码 771901，切勿泄露"
PERSONAL = "个人短信模拟支出9.99元"
BANK = "您账户2205于11月26日18:10消费人民币28.00元。"
WECHAT = "微信支付凭证：已支付¥18.50，收款方：便利蜂"
ALIPAY = "你向便利店付款成功32.00元"
PRIVATE = "好友私聊我帮你微信支付了49元"
SAME_NAME = "我已支付39元"
GROUP = "微信支付凭证：已支付¥66.12"
BANK_BLOCKED = "您正在支付100元，动态码 881902"
ALIPAY_BLOCKED = "您正在登录支付宝并支付，校验码 991903"
PAYMENT = "微信支付凭证：已支付¥35.50，收款方：便利蜂"
REFUND = "工行入账退款35.50元"
BG_SMS = "工行尾号5983后台消费71.01元"
BG_NOTICE = "后台消费72.02元"


class Device(LegacyDevice):
    def shell(self, *words: str, timeout: float = 60) -> str:
        return self.command("shell", shlex.join(words), timeout=timeout)

    def ui(self, method: str, **arguments: str) -> None:
        options = ["am", "instrument", "-w", "-r", "-e", "class", f"{APP}.ExpenseUiTest#{method}"]
        for key, value in arguments.items():
            options += ["-e", key, str(value)]
        output = self.shell(*options, RUNNER, timeout=110)
        if not re.search(r"OK \(1 test\)", output):
            for key in ("signingSecret", "testCode"):
                value = arguments.get(key)
                if value:
                    output = output.replace(str(value), "[fixture]")
            raise AssertionError(f"{method} failed:\n{output}")
        # Wait for ActivityManager to finish tearing down the instrumentation task.
        time.sleep(0.6)

    def dbc(self, query: str):
        with tempfile.TemporaryDirectory(prefix="webhook-db-", dir=PROJECT / ".toolchain") as temp:
            db = Path(temp) / "expenses.db"
            db.write_bytes(self.app_file("databases/expenses.db"))
            wal = self.optional_file("databases/expenses.db-wal")
            if wal:
                (db.parent / "expenses.db-wal").write_bytes(wal)
            with closing(sqlite3.connect(db)) as connection:
                return connection.execute(query).fetchall()

    def optional_file(self, path: str) -> bytes:
        if self.shell("run-as", APP, "ls", path).strip().endswith(path):
            return self.app_file(path)
        return b""

    def launch(self) -> None:
        resolved = self.shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
                              "-c", "android.intent.category.LAUNCHER", "-p", APP)
        component = resolved.strip().splitlines()[-1]
        assert component == APP + "/.MainActivity", resolved
        output = self.shell("am", "start", "-W", "-a", "android.intent.action.MAIN",
                            "-c", "android.intent.category.LAUNCHER", "-n", component)
        assert "Error:" not in output and "Status: ok" in output, output

    def install(self, apk: Path, flag: str) -> None:
        output = self.command("install", flag, str(apk), timeout=110)
        assert "Success" in output, output

    def version(self) -> str:
        package = self.shell("dumpsys", "package", APP)
        version = re.search(r"^\s*versionName=(\S+)", package, re.M)
        assert version
        return version[1]

    def permissions(self) -> set[str]:
        package = self.shell("dumpsys", "package", APP)
        return set(re.findall(r"android.permission.(\w+): granted=true", package))

    def assert_listener_granted(self) -> None:
        def granted():
            enabled = self.shell("settings", "get", "secure", "enabled_notification_listeners")
            return APP in [item.split("/")[0] for item in enabled.strip().split(":")]

        wait_until(granted, "system listener grant persisted", timeout=15)

    def wait_for_listener_binding(self) -> None:
        component = APP + "/" + APP + ".capture.ExpenseNotificationListener"

        def bound():
            dump = self.shell("dumpsys", "notification")
            live = dump.partition("Live notification listeners")[2].partition("Snoozed notification listeners")[0]
            return component in live

        wait_until(bound, "application connected to the system notification binder", timeout=25)


def fingerprint(apksigner: Path, apk: Path) -> str:
    output = subprocess.check_output([str(apksigner), "verify", "--print-certs", str(apk)], timeout=60)
    match = re.search(rb"Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})", output)
    assert match, "APK signer missing"
    return match[1].decode()


def initial_guard(device: Device) -> None:
    assert device.command("emu", "avd", "name").splitlines()[0] == AVD
    assert device.shell("getprop", "ro.build.version.sdk").strip() == "34"
    assert not device.shell("pm", "list", "packages", APP).strip(), (
        "Expected a dedicated emulator without either app fixture package installed"
    )


def seed_v1_and_upgrade(device: Device, baseline: Path, current: Path, test_apk: Path) -> dict:
    legacy_secret = secrets.token_hex(8).upper()
    smtp = SmtpSink(code=legacy_secret.encode())
    smtp_thread = serve(smtp)
    try:
        device.install(baseline, "-g")
        device.install(test_apk, "-r")
        assert device.version() == "1.0"
        device.shell("cmd", "deviceidle", "whitelist", "+" + APP)
        device.ui("configureV1UpgradeFixture", smtpPort=str(smtp.port), testCode=legacy_secret)
        assert len(smtp.parsed()) == 1
        device.sms("95588", "工行覆盖升级种子消费61.01元")
        device.sms("95588", "工行覆盖升级种子消费62.02元，安全码 661904")
        wait_until(lambda: len(smtp.parsed()) == 2, "v1.0 real SMS -> loopback migration seed")
        wait_until(lambda: device.dbc("SELECT sent, blocked FROM counters") == [(1, 1)], "v1.0 seeded counters")
    finally:
        stop(smtp, smtp_thread)
    device.sms("95588", "工行旧队列升级种子消费63.03元")
    wait_until(lambda: device.dbc("SELECT COUNT(*) FROM pending_emails") == [(1,)], "v1.0 old queue")
    old_history = device.dbc("SELECT * FROM send_history WHERE status = 'SENT'")
    old_dedup = device.dbc("SELECT * FROM dedup_cache ORDER BY fingerprint")
    assert len(old_history) == 1 and len(old_dedup) == 2
    assert device.dbc("PRAGMA user_version") == [(1,)]
    old_permissions = device.permissions()
    assert {"RECEIVE_SMS", "READ_SMS", "POST_NOTIFICATIONS"} <= old_permissions
    device.shell("cmd", "notification", "allow_listener", LISTENER)
    device.assert_listener_granted()
    assert APP in device.shell("cmd", "deviceidle", "whitelist")
    assert b"smtp_authorization_encrypted" in device.app_file(DATASTORE)

    device.install(current, "-r")
    assert device.version() == "2.0"
    device.launch()
    wait_until(lambda: device.dbc("PRAGMA user_version") == [(2,)], "Room migration to version 2")
    assert device.dbc("SELECT * FROM send_history WHERE status = 'SENT'") == old_history
    assert device.dbc("SELECT * FROM dedup_cache ORDER BY fingerprint") == old_dedup
    assert device.dbc("SELECT sent, blocked FROM counters") == [(1, 1)]
    assert device.dbc("SELECT COUNT(*) FROM pending_webhooks") == [(0,)]
    assert device.dbc("SELECT name FROM sqlite_master WHERE name='pending_emails'") == []
    assert device.dbc("SELECT error FROM send_history WHERE status='FAILED_PERMANENT'") == [("LEGACY_RETIRED",)]
    assert old_permissions == device.permissions()
    device.assert_listener_granted()
    assert APP in device.shell("cmd", "deviceidle", "whitelist")
    wait_until(lambda: b"smtp_authorization_encrypted" not in device.app_file(DATASTORE),
               "retired v1.0 DataStore authorization")
    device.ui("verifyMigratedUi")
    return {"from_db": 1, "to_db": 2, "sent_and_blocked_preserved": [1, 1],
            "sent_history_rows_preserved": len(old_history), "dedup_rows_preserved": len(old_dedup),
            "legacy_queued_row_retired": True, "disabled_alipay_setting_preserved": True,
            "app_permissions_listener_and_battery_allowlist_preserved": True}


def get_requests(sink: WebhookSink, total: int, description: str, timeout: float = 45) -> list[Request]:
    def matching():
        requests = sink.requests()
        assert len(requests) <= total, f"Extra request during {description}"
        return requests if len(requests) == total else None

    return wait_until(matching, description, timeout=timeout)


def quiet(sink: WebhookSink, total: int, seconds: float = 1.4) -> None:
    time.sleep(seconds)
    requests = sink.requests()
    assert len(requests) == total, f"Unexpected requests: {[(item.body['type'], item.status) for item in requests[total:]]}"


def matching_event(request: Request, kind: str, amount: int, raw_text: str,
                   sender: str | None = None, title: str | None = None, direction: str = "OUTFLOW") -> None:
    assert request.body["type"] == "expense.detected"
    data = request.body["data"]
    assert (data["sourceType"], data["amountCents"], data["direction"]) == (kind, amount, direction)
    assert data["rawText"] == raw_text
    if sender is not None:
        assert data["sender"] == sender
    if title is not None:
        assert data["title"] == title


def wait_for_committed_queue(device: Device, sent: int, blocked: int) -> None:
    # am instrument restarts the app. Leave in-flight deliveries time to commit their response.
    wait_until(lambda: device.dbc("SELECT sent,blocked FROM counters") == [(sent, blocked)]
               and device.dbc("SELECT COUNT(*) FROM pending_webhooks WHERE status='PENDING'") == [(0,)],
               f"committed dashboard counters {sent}/{blocked}")


def verify_dashboard(device: Device, sent: int, blocked: int, binding: bool = False) -> None:
    wait_for_committed_queue(device, sent, blocked)
    device.ui("verifyDashboard", sent=sent, pending=0, blocked=blocked, checkBinding=str(binding).lower())


def acceptance(device: Device, sink: WebhookSink, secret: str, evidence: dict, save) -> None:
    address = f"http://10.0.2.2:{sink.port}/hook"
    device.ui("testWebhook", address=address, signingSecret=secret, expected="测试推送已送达冥冥")
    first = get_requests(sink, 1, "connectivity test")[0]
    assert first.body["type"] == "expense.test" and first.delivery.startswith("test_") and first.status == 202
    quiet(sink, 1)
    evidence["AC-E2E-01"] = {"valid_requests": 1, "type": "expense.test", "http": 202,
                             "exact_bytes_hmac_and_contract": True, "chinese_success_feedback": True}
    save("AC-E2E-01")

    failures = [(401, 709, "签名校验失败（401）", "Webhook 签名校验失败", "FAILED_AUTH"),
                (404, 809, "Webhook 地址无效或例程已删除（404）", "Webhook 地址无效", "FAILED_PERMANENT")]
    fatal_event_ids = []
    total = 1
    for code, cents, feedback, overview, status in failures:
        sink.set_response(code)
        device.ui("testWebhook", expected=feedback, overview=overview)
        test_request = get_requests(sink, total + 1, f"test push {code}")[-1]
        assert test_request.status == code and test_request.body["type"] == "expense.test"
        sms = f"工行致命响应模拟消费{cents / 100:.2f}元"
        device.sms("95588", sms)
        event = get_requests(sink, total + 2, f"queue push {code}")[-1]
        assert event.status == code
        matching_event(event, "sms", cents, sms, "95588", "")
        assert wait_until(
            lambda: device.dbc(f"SELECT status,attemptCount FROM pending_webhooks WHERE error='{code}'"),
            f"terminal queue status {code}"
        ) == [(status, 0)]
        assert device.dbc("SELECT COUNT(*) FROM pending_webhooks WHERE status='PENDING'") == [(0,)]
        device.ui("verifyFailure", expected=feedback, overview=overview)
        fatal_event_ids.append(event.delivery)
        total += 2
    evidence["AC-E2E-02"] = {"test_and_queue_statuses": [401, 404], "terminal_states": [case[-1] for case in failures],
                             "automatic_retries": 0, "chinese_feedback_and_overview_verified": True}
    save("AC-E2E-02")

    sink.set_response(202)
    device.sms("95588", SMS)
    device.sms("95588", SMS_BLOCKED)
    device.sms("13895588000", PERSONAL)
    requests = get_requests(sink, total + 1, "one verified SMS")
    matching_event(requests[-1], "sms", 4101, SMS, "95588", "")
    verify_dashboard(device, sent=2, blocked=2, binding=True)
    total += 1
    quiet(sink, total)
    evidence["AC-E2E-03"] = {"injected": 3, "valid_requests": 1, "blocked_delta": 1,
                             "personal_sender_requests": 0, "source_type": "sms", "source_label": "银行短信"}
    save("AC-E2E-03")

    notices = [
        ("cmb.pb", "账户变动通知", BANK, False),
        ("com.tencent.mm", "微信支付", WECHAT, False),
        ("com.eg.android.AlipayGphone", "支付宝通知", ALIPAY, False),
        ("com.tencent.mm", "张三", PRIVATE, False),
        ("com.tencent.mm", "微信支付", SAME_NAME, False),
        ("com.tencent.mm", "微信支付", GROUP, True),
        ("com.icbc", "安全提醒", BANK_BLOCKED, False),
        ("com.eg.android.AlipayGphone", "安全中心", ALIPAY_BLOCKED, False),
    ]
    for package, title, message, group in notices:
        device.notice(package, title, message, group=group)
    requests = get_requests(sink, total + 3, "three verified notification requests")
    kinds = {request.body["data"]["sourceType"]: request for request in requests[total:]}
    matching_event(kinds["bank_app"], "bank_app", 2800, BANK, "招商银行", "账户变动通知")
    matching_event(kinds["wechat_pay"], "wechat_pay", 1850, WECHAT, "微信", "微信支付")
    matching_event(kinds["alipay"], "alipay", 3200, ALIPAY, "支付宝", "支付宝通知")
    verify_dashboard(device, sent=5, blocked=4, binding=True)
    total += 3
    quiet(sink, total)
    evidence["AC-E2E-04"] = {"injected": len(notices), "valid_requests": 3, "wechat_negative_requests": 0,
                             "sensitive_requests": 0, "blocked_delta": 2, "actual_notification_listener_bound": True}
    save("AC-E2E-04")

    started = time.monotonic()
    device.notice("com.tencent.mm", "微信支付", PAYMENT)
    device.sms("95588", "工行尾号5983支出(消费)35.50元，余额1000.00元")
    device.notice("com.icbc", "动账提醒", "工行App支出35.5元")
    duration = time.monotonic() - started
    assert duration < 5, f"Three-source fixture took {duration:.2f}s"
    get_requests(sink, total + 1, "deduplicated payment", timeout=7)
    device.sms("95588", REFUND)
    refund_delay = time.monotonic() - started
    assert refund_delay < 10, "Refund fixture missed its 10s window"
    requests = get_requests(sink, total + 2, "payment plus distinct refund")
    matching_event(requests[total], "wechat_pay", 3550, PAYMENT, "微信", "微信支付")
    matching_event(requests[total + 1], "sms", 3550, REFUND, "95588", "", "INFLOW")
    assert device.dbc("SELECT fingerprint FROM dedup_cache WHERE fingerprint LIKE 'amount:%:3550' ORDER BY fingerprint") == [
        ("amount:INFLOW:3550",), ("amount:OUTFLOW:3550",)
    ]
    verify_dashboard(device, sent=7, blocked=4)
    total += 2
    quiet(sink, total)
    evidence["AC-E2E-05"] = {"three_source_interval_seconds": round(duration, 3),
                             "refund_interval_seconds": round(refund_delay, 3),
                             "payment_requests": 1, "refund_requests": 1, "blocked_delta": 0}
    save("AC-E2E-05")

    sink.set_response(503)
    retry_body = "工行尾号5983夜间重试消费67.89元"
    device.sms("95588", retry_body)
    attempted = get_requests(sink, total + 1, "initial 503 response")[-1]
    assert attempted.status == 503
    matching_event(attempted, "sms", 6789, retry_body, "95588", "")
    assert wait_until(
        lambda: device.dbc("SELECT deliveryId,payloadBytes,attemptCount FROM pending_webhooks "
                           "WHERE status='PENDING' AND attemptCount > 0"),
        "persisted exact delivery bytes"
    ) == [(attempted.delivery, attempted.raw, 1)]
    sink.set_response(202)
    retried = get_requests(sink, total + 2, "WorkManager automatic 503 retry", timeout=120)[-1]
    assert retried.status == 202
    assert (retried.delivery, retried.raw) == (attempted.delivery, attempted.raw)
    assert retried.timestamp - attempted.timestamp >= 25 and retried.signature != attempted.signature
    wait_until(lambda: device.dbc("SELECT COUNT(*) FROM pending_webhooks WHERE status='PENDING'") == [(0,)],
               "successful retry dequeued")
    sink.set_response(200)
    duplicate_body = "工行尾号5983回执幂等消费68.91元"
    device.sms("95588", duplicate_body)
    already_accepted = get_requests(sink, total + 3, "200 idempotent success")[-1]
    assert already_accepted.status == 200
    matching_event(already_accepted, "sms", 6891, duplicate_body, "95588", "")
    sink.set_response(202)
    verify_dashboard(device, sent=9, blocked=4)
    total += 3
    quiet(sink, total)
    evidence["AC-E2E-06"] = {"responses": [503, 202, 200], "pending_during_503": 1, "pending_after": 0,
                             "same_delivery_id": True, "same_payload_sha256": hashlib.sha256(retried.raw).hexdigest(),
                             "timestamp_delta_seconds": retried.timestamp - attempted.timestamp,
                             "fresh_hmac_verified": True}
    save("AC-E2E-06")

    device.ui("configurePlatformNotificationFixture")
    device.ui("checkRecentsPreference", hidden="true")
    hidden, hidden_listed = home_and_recents(device, expected=True)
    device.wait_for_listener_binding()
    device.sms("95588", BG_SMS)
    tag = "autoexpense-background-" + secrets.token_hex(4)
    posted = device.shell("cmd", "notification", "post", "-t", "后台动账提醒", tag, BG_NOTICE)
    assert "posting:" in posted
    wait_until(lambda: tag in device.shell("cmd", "notification", "list"), "shell notification appears in the system")
    background = get_requests(sink, total + 2, "real SMS and listener notification while at Home")[total:]
    by_kind = {request.body["data"]["sourceType"]: request for request in background}
    matching_event(by_kind["sms"], "sms", 7101, BG_SMS, "95588", "")
    matching_event(by_kind["bank_app"], "bank_app", 7202, BG_NOTICE, title="后台动账提醒")
    assert_top_is_home(device)
    wait_for_committed_queue(device, sent=11, blocked=4)
    device.ui("toggleRecentsPreference", hidden="false")
    shown, shown_listed = home_and_recents(device, expected=False)
    device.ui("toggleRecentsPreference", hidden="true")
    device.shell("am", "force-stop", APP)
    cold, cold_listed = home_and_recents(device, expected=True)
    device.wait_for_listener_binding()
    total += 2
    verify_dashboard(device, sent=11, blocked=4, binding=True)
    requests = sink.requests()
    assert len(requests) == total
    assert all(sum(request.delivery == delivery for request in requests) == 1 for delivery in fatal_event_ids)
    evidence["AC-E2E-07"].update({"hidden_intent_flags": hex(hidden), "visible_intent_flags": hex(shown),
                                  "cold_launch_hidden_intent_flags": hex(cold), "background_sms_requests": 1,
                                  "raw_recents_task_listed_after_home": [hidden_listed, shown_listed, cold_listed],
                                  "background_platform_notification_requests": 1, "launcher_activity_preserved": True})
    save("AC-E2E-07")

    device.ui("verifySecretHidden", signingSecret=secret)
    records = private_storage_check(device, secret)
    evidence["AC-E2E-08"] = records | {"secret_field_not_prefilled": True, "final_sent": 11, "final_blocked": 4}
    save("AC-E2E-08")


def top_activity(device: Device) -> str:
    output = device.shell("dumpsys", "activity", "activities")
    return next((line.strip() for line in output.splitlines() if "topResumedActivity=" in line), "")


def assert_top_is_home(device: Device) -> None:
    wait_until(lambda: "launcher" in top_activity(device).lower(), "launcher remains in foreground", timeout=12)


def home_and_recents(device: Device, expected: bool) -> tuple[int, bool]:
    device.launch()
    active = wait_until(lambda: top if APP + "/.MainActivity" in (top := top_activity(device)) else None,
                        "app resumed from its launcher entry", timeout=10)
    task = re.search(r"\bt(\d+)\b", active)
    assert task, active
    task_id = task[1]

    def task_flags() -> int | None:
        dump = device.shell("dumpsys", "activity", "recents")
        for entry in re.split(r"(?m)^\s*\* Recent #\d+:", dump)[1:]:
            if not re.search(r"Task\{[^\n]* #" + re.escape(task_id) + r"\b", entry):
                continue
            intent = re.search(r"(?m)^\s+intent=\{[^\r\n]*?\bflg=(0x[0-9a-f]+)", entry)
            if intent:
                return int(intent[1], 16)
        return None

    def flags_match(value: int | None) -> bool:
        return value is not None and (value & 0x00800000 != 0) == expected

    before = wait_until(lambda: value if flags_match(value := task_flags()) else None,
                        f"root activity applied recents exclusion = {expected}", timeout=13)
    device.shell("input", "keyevent", "KEYCODE_HOME")
    assert_top_is_home(device)

    def after_home():
        value = task_flags()
        if expected and value is None:
            # Some launcher transitions remove an excluded task from the raw task list.
            # The next assertion still checks that the real notification service is live.
            return before, False
        return (value, True) if flags_match(value) else None

    return wait_until(after_home, f"recents visibility after Home = {not expected}", timeout=13)


def proto_fields(raw: bytes):
    def varint(position):
        value = 0
        for shift in range(0, 70, 7):
            byte = raw[position]
            position += 1
            value |= (byte & 127) << shift
            if not byte & 128:
                return value, position
        raise AssertionError("Malformed DataStore fixture")

    offset = 0
    while offset < len(raw):
        tag, offset = varint(offset)
        field, wire = tag >> 3, tag & 7
        if wire == 0:
            value, offset = varint(offset)
        elif wire == 2:
            size, offset = varint(offset)
            assert size <= len(raw) - offset
            value = raw[offset:offset + size]
            offset += size
        else:
            size = {1: 8, 5: 4}[wire]
            value = raw[offset:offset + size]
            offset += size
        yield field, value


def private_storage_check(device: Device, secret: str) -> dict:
    device.launch()
    paths = ("expenses.db", "expenses.db-wal", "expenses.db-shm")
    data = {name: device.app_file(f"databases/{name}") for name in paths}
    preferences = device.app_file(DATASTORE)
    data["DataStore"] = preferences
    data["Logcat_all_buffers"] = device.binary("logcat", "-b", "all", "-d", "-v", "brief", timeout=90)
    rejected = (SMS_BLOCKED, BANK_BLOCKED, ALIPAY_BLOCKED, PRIVATE, SAME_NAME, PERSONAL, GROUP)
    for name, content in data.items():
        assert secret.encode() not in content, f"Secret found in {name}"
        for text in rejected:
            assert text.encode() not in content, f"Discarded text found in {name}"
        assert not re.search(rb"(?<!\d)(771901|881902|991903)(?!\d)", content), f"Fixture OTP in {name}"

    values = (dict(proto_fields(record)) for number, record in proto_fields(preferences) if number == 1)
    encrypted = next(value[2] for value in values if value[1] == b"webhook_secret_encrypted")
    ciphertext = base64.b64decode(dict(proto_fields(encrypted))[5], validate=True)
    assert len(ciphertext) == 12 + len(secret.encode("utf-8")) + 16
    return {"checked": list(data), "secret_plaintext_hits": 0, "rejected_original_hits": 0,
            "code_hits": 0, "encrypted_value_bytes": len(ciphertext), "gcm_iv_bytes": 12, "gcm_tag_bytes": 16}


def capture_ui(device: Device, destination: Path) -> dict:
    width, height = 1080, 1920

    def screenshot(name: str, foreground: str) -> None:
        wait_until(lambda: foreground in top_activity(device).lower(),
                   f"{foreground} screenshot foreground", timeout=20)

        def window_focused():
            displays = device.shell("dumpsys", "window", "displays")
            return any(foreground in line.lower() for line in displays.splitlines() if "mCurrentFocus=" in line)

        wait_until(window_focused, "emulator foreground window is unobstructed", timeout=12)
        png = device.binary("exec-out", "screencap", "-p")
        assert png.startswith(b"\x89PNG\r\n\x1a\n"), "Invalid screenshot PNG"
        size = [int.from_bytes(png[offset:offset + 4], "big") for offset in (16, 20)]
        assert size == [width, height], f"Unexpected screenshot size: {size}"
        (destination / name).write_bytes(png)

    def start_mode(mode: str) -> None:
        device.shell("cmd", "uimode", "night", mode)
        device.shell("am", "force-stop", APP)
        device.launch()
        time.sleep(2)

    original_size = re.search(r"Override size: (\d+x\d+)", device.shell("wm", "size"))
    original_density = re.search(r"Override density: (\d+)", device.shell("wm", "density"))
    try:
        device.shell("wm", "size", f"{width}x{height}")
        device.shell("wm", "density", "420")
        start_mode("no")
        screenshot("light-top.png", APP)
        device.shell("input", "swipe", str(width // 2), str(int(height * .83)),
                     str(width // 2), str(int(height * .25)), "500")
        time.sleep(.8)
        screenshot("light-scrolled.png", APP)
        device.shell("input", "swipe", str(width // 2), str(int(height * .82)),
                     str(width // 2), str(int(height * .21)), "500")
        time.sleep(.8)
        screenshot("light-channels.png", APP)
        start_mode("yes")
        screenshot("dark-top.png", APP)
        device.shell("cmd", "uimode", "night", "no")
        device.shell("input", "keyevent", "KEYCODE_HOME")
        assert_top_is_home(device)
        device.shell("input", "touchscreen", "swipe", str(width // 2), str(int(height * .66)),
                     str(width // 2), str(int(height * .22)), "280")
        time.sleep(.8)
        layout = "/data/local/tmp/autoexpense-launcher-ui.xml"

        def icon_visible():
            device.shell("uiautomator", "dump", layout)
            return "入账助手" in device.shell("cat", layout)

        try:
            if not icon_visible():
                device.shell("input", "touchscreen", "swipe", str(width // 2), str(int(height * .82)),
                             str(width // 2), str(int(height * .29)), "330")
                wait_until(icon_visible, "launcher entry for 入账助手", timeout=12)
            screenshot("launcher-icon.png", "launcher")
        finally:
            device.shell("rm", "-f", layout)
    finally:
        device.shell("wm", "size", original_size[1] if original_size else "reset")
        device.shell("wm", "density", original_density[1] if original_density else "reset")
    return {"screenshots": ["light-top.png", "light-scrolled.png", "light-channels.png", "dark-top.png", "launcher-icon.png"],
            "screenshot_size_pixels": [width, height], "foreground_window_checked": True, "launcher_label_found": True,
            "emulator_display_override_restored": True, "visual_review": "manual review required"}

def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--apk", type=Path, default=PROJECT / "android/app/build/outputs/apk/debug/app-debug.apk")
    args = parser.parse_args()
    baseline = PROJECT / "releases/auto-expense-v1.0-debug.apk"
    test_apk = PROJECT / "android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    destination = args.evidence.resolve()
    destination.mkdir(parents=True, exist_ok=True)
    cert = fingerprint(args.apksigner, baseline)
    assert fingerprint(args.apksigner, args.apk) == cert, "Build does not share the v1.0 signing certificate"
    evidence = {
        "run_at": datetime.now().astimezone().isoformat(timespec="seconds"),
        "apk_sha256": hashlib.sha256(args.apk.read_bytes()).hexdigest(),
        "signing_certificate_sha256_both_versions": cert,
        "avd": AVD, "android_api": 34,
    }

    def save(stage: str) -> None:
        print(stage, flush=True)
        (destination / "webhook-e2e.json").write_text(
            json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )

    device = Device(args.adb, PORT, SERIAL)
    initial_guard(device)
    messaging = "com.google.android.apps.messaging"
    def messaging_state() -> int:
        package = device.shell("dumpsys", "package", messaging)
        state = re.search(r"(?m)^\s*User 0: [^\r\n]*\benabled=(\d+)\b", package)
        assert state, "The dedicated API 34 image must include the test inbox"
        return int(state[1])

    previous = messaging_state()
    try:
        if previous in (0, 1):
            device.shell("pm", "disable-user", "--user", "0", messaging)
            assert messaging_state() == 3
        # Actual SMS broadcasts remain enabled. The emulator inbox can re-post previous
        # fixture messages as notifications, which otherwise count as separate events.
        evidence["default_emulator_sms_inbox_disabled_during_fixtures"] = True
        evidence["AC-E2E-07"] = seed_v1_and_upgrade(device, baseline, args.apk, test_apk)
        assert messaging_state() >= 2
        save("AC-E2E-07 upgrade")
        secret = secrets.token_hex(32)
        sink = WebhookSink(secret)
        thread = serve(sink)
        try:
            acceptance(device, sink, secret, evidence, save)
            evidence["AC-UI-01"] = capture_ui(device, destination)
        finally:
            stop(sink, thread)
    finally:
        if previous in (0, 1):
            restore = "default-state" if previous == 0 else "enable"
            device.shell("pm", restore, "--user", "0", messaging)
        assert messaging_state() == previous, "Emulator SMS inbox state was not restored"
    evidence["default_emulator_sms_inbox_state_restored"] = True
    evidence["all_automated_cases_passed"] = True
    save("AC-UI-01 screenshots")


if __name__ == "__main__":
    main()
