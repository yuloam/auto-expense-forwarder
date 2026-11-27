"""Run the frozen v1.0.1 acceptance cases on a fresh, dedicated emulator."""
from __future__ import annotations

import argparse
import base64
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import tempfile
import threading
import time

from fake_smtp import SmtpSink

APP = "io.openbot.autoexpense"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
SMS_POSITIVE = "您尾号5983卡11月26日12:30工商银行支出(消费)35.50元，余额1000.00元。"
SENSITIVE_SMS = "您正在向XX商户支付100.00元，验证码654321，切勿泄露"
ALERT_BODY = "您正在支付100元，动态码882910"
ALIPAY_SENSITIVE = "您正在登录支付宝并支付，校验码778822"
PERSONAL_BODY = "今天消费了50元"
PRIVATE_CHAT = "今天中午吃饭我帮你微信支付了35元"
SAME_NAME_CHAT = "我已支付35元"
RETRY_SMS = "工行尾号5983本地测试支出67.89元"
DUPLICATE_SMS = "工行尾号5983本地测试支出45.67元"
CMB_NOTICE = "您账户2205于11月26日18:10消费人民币28.00元。"
WECHAT_NOTICE = "微信支付凭证：已支付¥18.50，收款方：便利蜂"
ALIPAY_NOTICE = "你向星巴克付款成功32.00元"
DATE = r"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}"


def wait_until(predicate, description: str, timeout: float = 45.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if result := predicate():
            return result
        time.sleep(0.4)
    raise AssertionError(f"Timed out: {description}")


class Device:
    def __init__(self, adb: Path, server_port: int, serial: str) -> None:
        self.args = [str(adb), "-P", str(server_port), "-s", serial]

    def binary(self, *args: str, timeout: float = 60) -> bytes:
        result = subprocess.run(self.args + list(args), stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, check=False, timeout=timeout)
        if result.returncode:
            # Command arguments may include a fixture authorization code.
            raise RuntimeError(f"ADB {args[0]} failed ({result.returncode})")
        return result.stdout

    def command(self, *args: str, timeout: float = 60) -> str:
        return self.binary(*args, timeout=timeout).decode("utf-8", errors="replace")

    def ui(self, method: str, **arguments: str) -> None:
        options = ["-e", "class", f"{APP}.ExpenseUiTest#{method}"]
        for key, value in arguments.items():
            options += ["-e", key, str(value)]
        output = self.command("shell", "am", "instrument", "-w", "-r", *options, RUNNER, timeout=110)
        if not re.search(r"OK \(1 test\)", output):
            for item in arguments.values():
                if len(str(item)) >= 16:
                    output = output.replace(str(item), "[fixture]")
            raise AssertionError(f"{method} failed:\n{output}")

    def sms(self, sender: str, body: str) -> None:
        result = self.command("emu", "sms", "send", sender, body)
        if "KO:" in result:
            raise AssertionError("Emulator refused a fixture SMS")

    def notice(self, package: str, title: str, body: str, *, group: bool = False) -> None:
        def encoded(value: str) -> str:
            return base64.b64encode(value.encode()).decode("ascii")

        output = self.command(
            "shell", "am", "broadcast", "-a", APP + ".debug.INJECT_NOTIFICATION",
            "-n", APP + "/.debug.DebugNotificationReceiver", "--es", "package", package,
            "--es", "title64", encoded(title), "--es", "text64", encoded(body),
            "--ez", "group", str(group).lower(),
        )
        assert "Broadcast completed" in output and "Permission Denial" not in output, "Injection failed"

    def app_file(self, path: str) -> bytes:
        return self.binary("exec-out", "run-as", APP, "cat", path)

    def dbc(self, query: str):
        with tempfile.TemporaryDirectory(prefix="expense-db-", dir=SCRATCH) as temp:
            db = Path(temp) / "expenses.db"
            for name in ("expenses.db", "expenses.db-wal"):
                (db.parent / name).write_bytes(self.app_file(f"databases/{name}"))
            with closing(sqlite3.connect(db)) as connection:
                return connection.execute(query).fetchall()


def message_matches(message, label: str, source: str, field_lines: list[str],
                    body: str, code: str) -> None:
    assert message.get_content_type() == "text/plain"
    assert message.get_content_charset().lower() == "utf-8"
    assert str(message["From"].addresses[0].addr_spec) == "123456789@qq.com"
    assert message["From"].addresses[0].display_name == "手机消费转发"
    assert str(message["To"].addresses[0].addr_spec) == "outlook@example.invalid"
    match = re.fullmatch(re.escape(f"[消费入账] {label} | {source} | ") + f"({DATE})", str(message["Subject"]))
    assert match, f"Unexpected subject for the {label} fixture"
    date = match.group(1)
    expected = "\n".join(field_lines + [f"[接收时间] {date}", "[原始内容]", body])
    assert message.get_content().replace("\r\n", "\n").rstrip("\n") == expected, f"Unexpected body for the {label} fixture"
    assert code not in message.as_string()


def sms_matches(message, body: str, code: str) -> None:
    message_matches(message, "银行消费短信", "95588",
                    ["[来源类型] 银行短信", "[规则名称] 银行消费短信", "[来源号码] 95588"], body, code)


def notice_matches(message, label: str, package: str, name: str, title: str, body: str, code: str) -> None:
    message_matches(message, label, name, ["[来源类型] 应用通知", f"[规则名称] {label}",
                    f"[应用包名] {package}", f"[应用名称] {name}", f"[通知标题] {title}"], body, code)


def serve(sink: SmtpSink) -> threading.Thread:
    thread = threading.Thread(target=sink.serve_forever, daemon=True)
    thread.start()
    return thread


def stop(sink: SmtpSink, thread: threading.Thread) -> None:
    sink.shutdown()
    sink.server_close()
    thread.join(timeout=3)


def no_more(sink: SmtpSink, number: int) -> None:
    time.sleep(2)
    assert len(sink.parsed()) == number, f"Expected exactly {number} SMTP message(s)"


def acceptance(device: Device, evidence: dict[str, object]) -> None:
    code = secrets.token_hex(8).upper()
    sink = SmtpSink(code=code.encode())
    service = serve(sink)
    try:
        device.ui("configureAndSend", smtpPort=str(sink.port), testCode=code)
        wait_until(lambda: len(sink.parsed()) == 1, "connection test")
        message_matches(sink.parsed()[0], "测试连通", "本地配置测试",
                        ["[来源类型] 连通测试", "[规则名称] 测试连通"],
                        "这是一封由消费自动入账助手发出的配置测试邮件，不包含真实消费金额，用于确认发信通道畅通。", code)
        no_more(sink, 1)
        evidence["AC-E2E-01"] = {"received": 1, "qq_normalized": True, "utf8_template_exact": True}

        sink.reject_auth = True
        device.ui("testAuthFailure")
        no_more(sink, 1)
        evidence["AC-E2E-02"] = {"smtp_status": 535, "chinese_error_and_dashboard_verified": True, "additional_received": 0}
        sink.reject_auth = False
        # Explicitly re-test configuration to release the global SMTP auth hold.
        device.ui("configureAndSend", smtpPort=str(sink.port), testCode=code)
        no_more(sink, 2)

        activity = APP + "/.MainActivity"
        device.command("shell", "cmd", "notification", "allow_listener", APP + "/.capture.ExpenseNotificationListener")
        device.command("shell", "am", "start", "-W", "-n", activity)
        device.ui("verifyDashboard", sent=0, pending=0, blocked=0, checkBinding="true")

        device.sms("95588", SMS_POSITIVE)
        device.sms("95588", SENSITIVE_SMS)
        device.sms("13895588000", PERSONAL_BODY)
        wait_until(lambda: len(sink.parsed()) == 3, "single SMS forward")
        sms_matches(sink.parsed()[2], SMS_POSITIVE, code)
        device.ui("verifyDashboard", sent=1, pending=0, blocked=1)
        no_more(sink, 3)
        evidence["AC-E2E-03"] = {"cases": 3, "received": 1, "sensitive_blocked": 1, "personal_received": 0}

        device.notice("cmb.pb", "账户变动通知", CMB_NOTICE)
        device.notice("com.icbc", "安全提醒", ALERT_BODY)
        device.notice("com.tencent.mm", "微信支付", WECHAT_NOTICE)
        device.notice("com.tencent.mm", "张三", PRIVATE_CHAT)
        device.notice("com.tencent.mm", "微信支付", SAME_NAME_CHAT)
        device.notice("com.tencent.mm", "微信支付", WECHAT_NOTICE.replace("18.50", "20.00"), group=True)
        device.notice("com.eg.android.AlipayGphone", "支付宝通知", ALIPAY_NOTICE)
        device.notice("com.eg.android.AlipayGphone", "安全中心", ALIPAY_SENSITIVE)
        wait_until(lambda: len(sink.parsed()) == 6, "three notification forwards")
        recent = {str(mail["Subject"]).split(" | ")[0]: mail for mail in sink.parsed()[3:]}
        cases = [
            ("银行App动账", "cmb.pb", "招商银行", "账户变动通知", CMB_NOTICE),
            ("微信支付通知", "com.tencent.mm", "微信", "微信支付", WECHAT_NOTICE),
            ("支付宝消费通知", "com.eg.android.AlipayGphone", "支付宝", "支付宝通知", ALIPAY_NOTICE),
        ]
        for label, package, name, title, body in cases:
            notice_matches(recent[f"[消费入账] {label}"], label, package, name, title, body, code)
        device.ui("verifyDashboard", sent=4, pending=0, blocked=3, checkBinding="true")
        no_more(sink, 6)
        evidence["AC-E2E-04"] = {"cases": 8, "received": 3, "wechat_negative_received": 0,
                                  "sensitive_received": 0, "actual_listener_bound": True}

        start = time.monotonic()
        device.sms("95588", DUPLICATE_SMS)
        time.sleep(1.3)  # Give the two real PDUs different network timestamps.
        device.sms("95588", DUPLICATE_SMS)
        duplicate_interval = time.monotonic() - start
        assert duplicate_interval < 10
        wait_until(lambda: len(sink.parsed()) == 7, "deduplicated SMS")
        sms_matches(sink.parsed()[6], DUPLICATE_SMS, code)
        no_more(sink, 7)
        port = sink.port
        stop(sink, service)
        device.sms("95588", RETRY_SMS)
        wait_until(
            lambda: device.dbc("SELECT attemptCount FROM pending_emails WHERE status='PENDING' AND attemptCount>0"),
            "persisted automatic retry",
        )
        device.ui("verifyDashboard", sent=5, pending=1, blocked=3)
        sink = SmtpSink(port, code.encode())
        service = serve(sink)
        wait_until(lambda: len(sink.parsed()) == 1, "automatic retry after local SMTP restore", timeout=120)
        sms_matches(sink.parsed()[0], RETRY_SMS, code)
        device.ui("verifyDashboard", sent=6, pending=0, blocked=3)
        no_more(sink, 1)
        evidence["AC-E2E-05"] = {"duplicate_interval_seconds_max": round(duplicate_interval, 3),
                                  "dedup_received": 1, "retry_received": 1, "pending_after_retry": 0}
        check_privacy(device, code)
        evidence["AC-E2E-06"] = {"blocked_originals_found_db_datastore_logcat": 0,
                                  "placeholder_code_found_db_datastore_logcat": 0,
                                  "encrypted_datastore_value_bytes": 44,
                                  "sent_count": 6, "blocked_count": 3}
    finally:
        if service.is_alive():
            stop(sink, service)


def check_privacy(device: Device, code: str) -> None:
    db = [device.app_file("databases/" + filename)
          for filename in ("expenses.db", "expenses.db-wal", "expenses.db-shm")]
    datastore = device.app_file("files/datastore/expense_settings.preferences_pb")
    counters = device.dbc("SELECT sent, blocked FROM counters")
    assert counters == [(6, 3)]
    assert device.dbc("SELECT COUNT(*) FROM send_history") == [(6,)]
    assert device.dbc("SELECT COUNT(*) FROM pending_emails") == [(0,)]
    marker = datastore.index(b"smtp_authorization_encrypted")
    cipher_strings = re.findall(rb"[A-Za-z0-9+/]{58,60}={0,2}", datastore[marker:])
    assert any(len(base64.b64decode(value, validate=True)) == 44 for value in cipher_strings if len(value) % 4 == 0)
    logcat = device.binary("logcat", "-b", "all", "-d", "-v", "brief", timeout=90)
    records = dict(zip(("SQLite", "WAL", "SHM", "DataStore", "Logcat"), db + [datastore, logcat]))
    markers = {
        "authorization fixture": code, "rejected bank SMS": SENSITIVE_SMS,
        "rejected bank notification": ALERT_BODY, "rejected Alipay notification": ALIPAY_SENSITIVE,
        "private chat": PRIVATE_CHAT, "same name chat": SAME_NAME_CHAT, "personal SMS": PERSONAL_BODY,
    }
    for name, entry in records.items():
        for label, marker in markers.items():
            assert marker.encode() not in entry, f"{label} present in {name}"
        # Whole numeric codes only. System contacts log unrelated longer numbers
        # which may have coincidentally identical digit substrings.
        assert not re.search(rb"(?<!\d)(654321|882910|778822)(?!\d)", entry), f"Fixture OTP present in {name}"


PROJECT = Path(__file__).resolve().parents[2]
SCRATCH = PROJECT / ".toolchain" / "e2e-scratch"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", type=Path, required=True)
    parser.add_argument("--adb-port", type=int, default=5037)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", default="AutoExpense_API34")
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    assert re.fullmatch(r"emulator-\d+", args.serial), "A real device is not allowed"
    device = Device(args.adb, args.adb_port, args.serial)
    avd_name = device.command("emu", "avd", "name").splitlines()[0].strip()
    assert avd_name == args.avd, "Unexpected AVD name"
    api = device.command("shell", "getprop", "ro.build.version.sdk").strip()
    assert api == "34", "Use a dedicated API 34 emulator"
    SCRATCH.mkdir(parents=True, exist_ok=True)
    for package in (APP, APP + ".test"):
        existing = device.command("shell", "pm", "list", "packages", package)
        assert f"package:{package}" not in existing.splitlines(), "Use a fresh dedicated AVD"
    output = PROJECT / "android" / "app" / "build" / "outputs" / "apk"
    device.command("install", "-g", str(output / "debug" / "app-debug.apk"), timeout=90)
    device.command("install", str(output / "androidTest" / "debug" / "app-debug-androidTest.apk"), timeout=90)
    evidence: dict[str, object] = {"avd": avd_name, "api": int(api),
                                  "apk_sha256": hashlib.sha256((output / "debug" / "app-debug.apk").read_bytes()).hexdigest(),
                                  "utc": datetime.now(timezone.utc).isoformat()}
    try:
        acceptance(device, evidence)
    finally:
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(json.dumps(evidence, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print("AC-E2E-01 through AC-E2E-06 passed.")


if __name__ == "__main__":
    main()
