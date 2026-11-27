"""v2.1 fixtures on the dedicated API 34 AVD; only local mock HTTP requests."""
from __future__ import annotations

import argparse
from datetime import datetime, timedelta
import hashlib
import hmac
import json
import re
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from xml.etree import ElementTree

from fake_webhook import SOURCE_LABELS, validate_body
from run_webhook_e2e import (
    APP, AVD, DATASTORE, LISTENER, PORT, PROJECT, SERIAL, Device, assert_top_is_home,
    fingerprint, home_and_recents, initial_guard, private_storage_check, serve, stop, top_activity, wait_until,
)

ROOT = PROJECT / "releases"
MAUS_PATH = "/omb/hooks/wh_fixture21"
BEIJING = "%Y-%m-%d %H:%M:%S"


def beijing(utc: str) -> str:
    return (datetime.strptime(utc, "%Y-%m-%dT%H:%M:%SZ") + timedelta(hours=8)).strftime(BEIJING)


def validate_item(item: dict, occurred_at: str) -> None:
    assert item["receivedAt"] == beijing(occurred_at)
    assert re.fullmatch(r"exp_\d+_[0-9a-f]{16}", item["itemId"])
    assert item["sourceLabel"] == SOURCE_LABELS[item["sourceType"]]
    assert item["direction"] in {"OUTFLOW", "INFLOW", "UNKNOWN"}
    amount = item["amountCents"]
    assert amount is None or type(amount) is int and amount > 0
    expected = f"{amount // 100}.{amount % 100:02d}" if amount is not None else None
    assert item["amountYuan"] == expected
    assert 0 < len(item["rawText"].encode()) <= 4_000
    assert {"sender", "title", "merchant", "paymentMethod", "cardLast4"} <= item.keys()


class Mock(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, bearer: str, hmac_key: str) -> None:
        super().__init__(("127.0.0.1", 0), Handler)
        self.bearer = bearer
        self.hmac_key = hmac_key.encode()
        self.lock = threading.Lock()
        self.received = []
        self.rejected = 0
        self.code = 202
        self.sequence = []
        self.delivered = {}
        self.accept_before_503 = False

    def respond(self, code=202, sequence=(), accept_before_503=False):
        with self.lock:
            self.code = code
            self.sequence = list(sequence)
            self.accept_before_503 = accept_before_503

    def requests(self):
        with self.lock:
            assert self.rejected == 0, "Mock rejected envelope or authentication"
            return self.received[:]

    def record(self, delivery, raw, body, mode):
        with self.lock:
            status = self.sequence.pop(0) if self.sequence else self.code
            key = mode, delivery
            duplicate = status in (200, 202) and key in self.delivered
            if duplicate:
                assert self.delivered[key] == raw
            if status in (200, 202) or (status == 503 and self.accept_before_503):
                self.delivered[key] = raw
            self.received.append((delivery, raw, body, mode, status, time.time(), duplicate))
            return status, duplicate


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def header(self, name):
        values = self.headers.get_all(name)
        assert values and len(values) == 1
        return values[0]

    def do_POST(self):
        duplicate = False
        try:
            assert self.header("Content-Type").lower() == "application/json; charset=utf-8"
            size = int(self.header("Content-Length"))
            assert 0 < size <= 44_000
            self.connection.settimeout(5)
            raw = self.rfile.read(size)
            assert len(raw) == size
            body = json.loads(raw)
            assert isinstance(body, dict) and body.keys() == {"type", "occurredAt", "data"}
            kind = body["type"]
            if self.path == MAUS_PATH:
                mode = "openmausbot"
                assert hmac.compare_digest(self.header("Authorization"), "Bearer " + self.server.bearer)
                assert not any(header.lower().startswith("x-openbot-") for header in self.headers)
                assert self.header("X-Event-Type") == kind
                delivery = self.header("Idempotency-Key")
                assert re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,199}", delivery)
            else:
                assert self.path == "/hook"
                mode = "openbot_hmac"
                assert not self.headers.get("Authorization") and not self.headers.get("Idempotency-Key")
                delivery = self.header("x-openbot-delivery-id")
                stamp = self.header("x-openbot-timestamp")
                assert abs(time.time() - int(stamp)) <= 300
                expected = "sha256=" + hmac.digest(
                    self.server.hmac_key, f"{stamp}.{delivery}.".encode() + raw, "sha256"
                ).hex()
                assert hmac.compare_digest(expected, self.header("x-openbot-signature"))
            legacy_envelope = mode == "openbot_hmac" and kind in {"expense.test", "expense.detected"} and (
                "itemId" not in body["data"] and "appVersion" not in body["data"]
            )
            if legacy_envelope:
                validate_body(raw)
            elif kind == "expense.test":
                assert delivery.startswith("test_")
                assert body["data"] == {"message": "connectivity_check", "sentAt": beijing(body["occurredAt"]),
                                        "appVersion": "2.1", "protocolMode": mode}
            elif kind == "expense.detected":
                validate_item(body["data"], body["occurredAt"])
                assert delivery == body["data"]["itemId"]
            else:
                assert kind == "expense.batch"
                batch = body["data"]
                assert batch.keys() == {"schemaVersion", "batchId", "sentAt", "itemCount",
                                        "windowStartAt", "windowEndAt", "items"}
                assert re.fullmatch(r"batch_\d+_[0-9a-f]{16}", delivery) and delivery == batch["batchId"]
                assert batch["schemaVersion"] == "2.1" and batch["sentAt"] == beijing(body["occurredAt"])
                items = batch["items"]
                assert len(items) == batch["itemCount"] and 1 <= len(items) <= 20
                assert len({item["itemId"] for item in items}) == len(items)
                assert batch["windowStartAt"] == items[0]["receivedAt"]
                assert batch["windowEndAt"] == items[-1]["receivedAt"]
                assert [i["receivedAt"] for i in items] == sorted(i["receivedAt"] for i in items)
                for item in items:
                    validate_item(item, item["occurredAt"])
            status, duplicate = self.server.record(delivery, raw, body, mode)
        except (AssertionError, OSError, ValueError, TypeError, KeyError):
            with self.server.lock:
                self.server.rejected += 1
            status = 400
        payload = b'{"duplicate":true}' if duplicate else b"{}"
        self.send_response(status)
        if status == 429:
            self.send_header("Retry-After", "12")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


def await_request(server, total, timeout=45):
    def enough():
        rows = server.requests()
        return rows if len(rows) >= total else None
    rows = wait_until(enough, f"{total} validated mock requests", timeout)
    return rows[total - 1]


def scalar(device, sql):
    return device.dbc(sql)[0][0]


def staged(device, count):
    wait_until(lambda: scalar(device, "SELECT count(*) FROM staged_expenses") == count, f"{count} staged")
    

def next_status(device, status, code):
    return wait_until(lambda: (rows or None) if (rows := device.dbc(
        f"SELECT deliveryId,nextRetryAt FROM pending_webhooks WHERE status='{status}' AND error='{code}'"
    )) else None, f"{status} {code} committed")


def visible_tree(device):
    layout = "/data/local/tmp/autoexpense-v21-acceptance.xml"
    device.shell("uiautomator", "dump", "--compressed", layout, timeout=18)
    return ElementTree.fromstring(device.shell("cat", layout))


def click_retry(device):
    device.launch()
    def retry_button():
        root = visible_tree(device)
        return next((n.get("bounds") for n in root.iter("node") if n.get("text") in ("立即发送", "立即补发")), None)
    button = wait_until(retry_button, "the dashboard retry button is visible", 12)
    left, top, right, bottom = map(int, re.findall(r"\d+", button))
    device.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def verify_visible(device, *labels):
    def matched():
        texts = [node.get("text", "") for node in visible_tree(device).iter("node")]
        return all(any(label in text for text in texts) for label in labels)
    wait_until(matched, "dashboard text rendered", 12)


def set_profile(device, label, detail):
    device.ui("selectProfileV21", profile=label, detail=detail)
    device.launch()


def shoot(device, dest):
    assert scalar(device, "SELECT COUNT(*) FROM staged_expenses") > 0
    original_size = re.search(r"Override size: (\d+x\d+)", device.shell("wm", "size"))
    original_density = re.search(r"Override density: (\d+)", device.shell("wm", "density"))

    def frame(name, window):
        wait_until(lambda: window in top_activity(device).lower(), f"{window} foreground", 20)
        def focused():
            displays = device.shell("dumpsys", "window", "displays")
            return any(window in line.lower() for line in displays.splitlines() if "mCurrentFocus=" in line)
        wait_until(focused, "unobstructed focused window", 15)
        with (dest / name).open("wb") as handle:
            png = device.binary("exec-out", "screencap", "-p")
            assert png[:8] == b"\x89PNG\r\n\x1a\n" and png[16:24] == bytes.fromhex("0000043800000780")
            handle.write(png)

    try:
        device.shell("wm", "size", "1080x1920")
        device.shell("wm", "density", "390")
        for mode, theme in (("no", "light"), ("yes", "dark")):
            device.shell("cmd", "uimode", "night", mode)
            device.shell("am", "force-stop", APP)
            device.launch()
            time.sleep(2)
            verify_visible(device, "攒批中", "冥冥直推已就绪 · OpenBot", "2 分钟合批",
                           "收到后攒满 2 分钟 · 全部通知合并直推")
            frame(f"{theme}-top.png", APP)
            device.shell("input", "swipe", "540", "1640", "540", "450", "550")
            time.sleep(.6)
            frame(f"{theme}-permissions.png", APP)
            device.shell("input", "swipe", "540", "1395", "540", "570", "600")
            time.sleep(.6)
            frame(f"{theme}-channels.png", APP)
            for _ in range(3):
                device.shell("input", "swipe", "540", "1675", "540", "370", "300")
            time.sleep(.6)
            frame(f"{theme}-history.png", APP)
        device.shell("cmd", "uimode", "night", "no")
        device.shell("input", "keyevent", "KEYCODE_HOME")
        assert_top_is_home(device)
        device.shell("input", "touchscreen", "swipe", "540", "1630", "540", "390", "290")
        time.sleep(1)
        layout = "/data/local/tmp/autoexpense-v21-ui.xml"
        try:
            def visible():
                device.shell("uiautomator", "dump", layout)
                return "入账助手" in device.shell("cat", layout)
            for _ in range(4):
                if visible():
                    break
                device.shell("input", "touchscreen", "swipe", "540", "1550", "540", "380", "400")
            else:
                raise AssertionError("Adaptive launcher icon is outside the app drawer")
            frame("launcher-icon.png", "launcher")
        finally:
            device.shell("rm", "-f", layout)
    finally:
        device.shell("cmd", "uimode", "night", "no")
        device.shell("wm", "size", original_size[1] if original_size else "reset")
        device.shell("wm", "density", original_density[1] if original_density else "reset")


def cases(device, server, old_key, new_key, save, destination, phase="full"):
    host = f"http://10.0.2.2:{server.server_address[1]}"
    count = len(server.requests())
    initial_sent = scalar(device, "SELECT sent FROM counters") - {"full": 0, "privacy": 15, "visual": 19}[phase]
    def fetch(timeout=45):
        nonlocal count
        count += 1
        return await_request(server, count, timeout)
    def sent(value):
        value += initial_sent - 1
        wait_until(lambda: scalar(device, "SELECT sent FROM counters") == value, f"sent={value}")
    def check_batch(row, n, amounts):
        assert row[2]["type"] == "expense.batch" and row[2]["data"]["itemCount"] == n
        actual = [i["amountCents"] for i in row[2]["data"]["items"]]
        assert actual == amounts, f"unexpected fixture amounts for {row[3]}: {actual} vs {amounts}"
        return row[2]["data"]["items"]
    def run_sms(amount):
        device.sms("95588", f"工行尾号5983卡消费{amount}元")
    def resend():
        click_retry(device)

    if phase == "full":
        run_sms("42.21")
        staged(device, 1)
        resend()
        hmac_batch = fetch()
        assert hmac_batch[3] == "openbot_hmac"
        check_batch(hmac_batch, 1, [4221])
        sent(2)
        run_sms("35.50")
        staged(device, 1)
        first_at = scalar(device, "SELECT receivedAt FROM staged_expenses")
        device.notice("com.tencent.mm", "微信支付", "微信支付凭证：已支付¥18.50，收款方：便利蜂")
        staged(device, 2)
        def late_fixture_due():
            assert len(server.requests()) == count
            return int(device.shell("date", "+%s%3N").strip()) >= first_at + 100_000
        wait_until(late_fixture_due, "100 seconds from first staged item", 110)
        device.notice("com.eg.android.AlipayGphone", "支付宝", "支付宝花呗消费62.00元")
        staged(device, 3)
        verify_visible(device, "攒批中：3 笔")
        assert len(server.requests()) == count
        row = fetch(65)
        assert row[3] == "openbot_hmac"
        items = check_batch(row, 3, [3550, 1850, 6200])
        assert items[0]["cardLast4"] == "5983" and items[1]["merchant"] == "便利蜂"
        assert items[2]["paymentMethod"] == "支付宝-花呗"
        final_at = int(re.search(r"exp_(\d+)_", items[-1]["itemId"])[1])
        sealed_at = int(re.search(r"batch_(\d+)_", row[0])[1])
        seal_delay = (sealed_at - first_at) / 1000
        late_item_delay = (final_at - first_at) / 1000
        assert 120 <= seal_delay <= 145 and 100 <= late_item_delay < 120, (seal_delay, late_item_delay)
        sent(5)
        save("02", {"item_count": 3, "signed_openbot": True, "early_requests": 0,
                    "first_to_seal_seconds": round(seal_delay, 3),
                    "first_to_last_seconds": round(late_item_delay, 3)})

        wechat = "微信支付凭证：已支付¥35.50，收款方：便利蜂"
        sms = "工行尾号5983卡消费35.50元，余额1000.00元"
        app = "消费35.50元，商户：便利蜂"
        refund = "工行入账退款35.50元"
        blocked_before = scalar(device, "SELECT blocked FROM counters")
        device.notice("com.tencent.mm", "微信支付", wechat)
        device.notice("com.tencent.mm", "微信支付", wechat)
        device.sms("95588", sms)
        device.notice("com.icbc", "工行", app)
        device.sms("95588", refund)
        staged(device, 4)
        assert len(server.requests()) == count
        resend()
        row = fetch()
        items = check_batch(row, 4, [3550] * 4)
        assert {item["rawText"]: item["direction"] for item in items} == {
            wechat: "OUTFLOW", sms: "OUTFLOW", app: "OUTFLOW", refund: "INFLOW",
        }
        assert {item["rawText"]: item["sourceType"] for item in items} == {
            wechat: "wechat_pay", sms: "sms", app: "bank_app", refund: "sms",
        }
        assert scalar(device, "SELECT blocked FROM counters") == blocked_before
        staged(device, 0)
        sent(9)
        assert len(server.requests()) == count
        save("03", {"item_count": 4, "outflows": 3, "refunds": 1, "exact_replays_dropped": 1,
                    "blocked_increment": 0, "manual_flush": True})

        run_sms("43.21")  # An existing staged payment is sealed atomically when the mode switches.
        staged(device, 1)
        device.ui("configureMausV21", address=host + MAUS_PATH, signingSecret=new_key,
                  sent=str(initial_sent + 9), checkAutoSelection="true")
        device.launch()
        requests = [fetch(), fetch()]
        test, = [r for r in requests if r[2]["type"] == "expense.test"]
        switched, = [r for r in requests if r[2]["type"] == "expense.batch"]
        check_batch(switched, 1, [4321])
        assert test[3] == switched[3] == "openmausbot"
        staged(device, 0)
        sent(10)
        save("07", {"migration": "2 -> 3", "v2_stored_event_reused_exact_body_and_key": True,
                    "hmac_batch_validated": True, "switch_sealed_staged": True})
        save("01", {"clipboard_split": True, "auto_selected_openmausbot": True,
                    "test_requests": 1, "test_not_counted": True})

        run_sms("51.01")
        run_sms("52.02")
        staged(device, 2)
        ids = device.dbc("SELECT itemId FROM staged_expenses ORDER BY id")
        device.shell("am", "force-stop", APP)
        staged(device, 2)
        device.launch()
        assert device.dbc("SELECT itemId FROM staged_expenses ORDER BY id") == ids
        resend()
        row = fetch()
        check_batch(row, 2, [5101, 5202])
        assert [(item["itemId"],) for item in row[2]["data"]["items"]] == ids
        sent(12)
        assert len(server.requests()) == count
        save("04", {"force_stop_persisted_and_flushed_once": True})

        server.respond(sequence=[429, 503], accept_before_503=True)
        run_sms("53.03")
        staged(device, 1)
        resend()
        limited = fetch()
        assert limited[4] == 429
        next_status(device, "PENDING", "429")
        verify_visible(device, "限流退避（429）", "服务端限流")
        busy = fetch(45)
        assert busy[4] == 503 and busy[5] - limited[5] >= 11.5
        next_status(device, "PENDING", "503")
        ok = fetch(95)
        assert ok[4] == 202 and ok[5] - busy[5] >= 59 and ok[6]
        assert limited[:2] == busy[:2] == ok[:2]
        sent(13)
        save("05", {"http_codes": [429, 503, 202], "same_bytes_and_key": True, "duplicate_202_dequeued": True,
                    "retry_delays_seconds": [round(busy[5] - limited[5], 2), round(ok[5] - busy[5], 2)]})

        for code, status, overview, feedback in [
            (409, "FAILED_PAUSED", "已暂停（409）", "已暂停（409）"),
            (401, "FAILED_AUTH", "Webhook 鉴权失败", "鉴权失败（401）"),
            (404, "FAILED_PERMANENT", "Webhook 地址无效", "Webhook 地址无效或自动化已删除（404）"),
        ]:
            server.respond(code)
            run_sms(f"{code / 10:.2f}")
            staged(device, 1)
            resend()
            first = fetch()
            assert first[4] == code
            next_status(device, status, str(code))
            verify_visible(device, overview, feedback)
            assert len(server.requests()) == count
            server.respond()
            resend()
            accepted = fetch()
            assert accepted[:2] == first[:2] and accepted[4] == 202
        sent(16)
        save("06", {"retained_http_codes": [409, 401, 404], "reused_key_and_bytes": True})

        tables = ("staged_expenses", "pending_webhooks", "send_history", "dedup_cache")
        before = {table: scalar(device, f"SELECT count(*) FROM {table}") for table in tables}
        blocked_before = scalar(device, "SELECT blocked FROM counters")
        protected = ("工行消费30元，验证码892731", "工行消费31元，动态码849572", "支付宝付款成功32元 OTP 683917")
        device.sms("95588", protected[0])
        device.sms("95588", protected[1])
        device.notice("com.eg.android.AlipayGphone", "支付宝", protected[2])
        wait_until(lambda: scalar(device, "SELECT blocked FROM counters") == blocked_before + 3, "three blocked")
        assert before == {table: scalar(device, f"SELECT count(*) FROM {table}") for table in tables}
        assert len(server.requests()) == count
        audit = private_storage_check(device, new_key)
        logs = device.binary("logcat", "-d", "-b", "all")
        storage = b"".join(device.optional_file(path) for path in (
            DATASTORE, "databases/expenses.db", "databases/expenses.db-wal", "databases/expenses.db-shm",
        ))
        for text in (new_key, old_key, *protected, "892731", "849572", "683917"):
            assert text.encode() not in logs and text.encode() not in storage
        save("08", {"blocked_increment": 3, "database_rows_unchanged": True,
                    "plaintext_fixture_matches_in_app_files_or_logcat": 0, "storage": audit})

    if phase != "visual":
        wifi_was_on = device.shell("settings", "get", "global", "wifi_on").strip() != "0"
        data_was_on = device.shell("settings", "get", "global", "mobile_data").strip() != "0"
        # Airplane mode shuts off the emulator's SMS radio as well as its network.
        # Stage a native SMS first, then exercise sealing and transmission offline.
        run_sms("65.01")
        staged(device, 1)
        device.shell("cmd", "connectivity", "airplane-mode", "enable")
        try:
            device.shell("svc", "wifi", "disable")
            device.shell("svc", "data", "disable")
            wait_until(lambda: "Active default network: none" in device.shell("dumpsys", "connectivity"),
                       "emulator offline", 20)
            resend()
            wait_until(lambda: scalar(device, "SELECT COUNT(*) FROM pending_webhooks WHERE status='PENDING'") == 1,
                       "offline batch durably queued")
            assert len(server.requests()) == count
        finally:
            device.shell("cmd", "connectivity", "airplane-mode", "disable")
            if wifi_was_on:
                device.shell("svc", "wifi", "enable")
            if data_was_on:
                device.shell("svc", "data", "enable")
        check_batch(fetch(75), 1, [6501])
        sent(17)
        save("offline", {"queued_before_network_resume": True, "sent_after_resume": True})

        device.ui("configurePlatformNotificationFixture")
        device.ui("checkRecentsPreference", hidden="true")
        device.ui("toggleRecentsPreference", hidden="false")
        home_and_recents(device, expected=False)
        device.ui("toggleRecentsPreference", hidden="true")
        home_and_recents(device, expected=True)
        device.wait_for_listener_binding()
        run_sms("66.01")
        tag = "autoexpense-v21-background"
        posted = device.shell("cmd", "notification", "post", "-t", "后台动账提醒", tag, "后台消费67.02元")
        assert "posting:" in posted
        wait_until(lambda: tag in device.shell("cmd", "notification", "list"), "actual notification posted")
        staged(device, 2)
        row = fetch(155)
        check_batch(row, 2, [6601, 6702])
        sent(19)
        save("09", {"recents_both_directions": True, "real_sms_and_notification_listener": True, "background_batch_item_count": 2})

        set_profile(device, "立即直推", "每笔捕获后立即发送")
        run_sms("68.02")
        single = fetch()
        assert single[2]["type"] == "expense.detected"
        staged(device, 0)
        sent(20)
        save("immediate", {"event": "expense.detected", "staged_count": 0})

    device.ui("testWebhook", protocol="OpenBot", address=host + "/hook", signingSecret=old_key,
              expected="测试推送已送达冥冥")
    assert fetch()[3] == "openbot_hmac"
    set_profile(device, "2 分钟合批", "收到后攒满 2 分钟 · 全部通知合并直推")
    run_sms("69.02")
    staged(device, 1)
    shoot(device, destination)
    assert len(server.requests()) == count
    save("UI-01", {"dimensions": [1080, 1920], "files": sorted(p.name for p in destination.glob("*.png"))})


    # Alter the fixture clock values only while the app is stopped, then start
    # through the normal launcher. The pending ID remains the one assigned at capture.
    device.launch()
    due_item = device.dbc("SELECT itemId FROM staged_expenses")
    device.shell("am", "force-stop", APP)
    device.shell("run-as", APP, "sqlite3", "databases/expenses.db",
                 f"UPDATE staged_expenses SET receivedAt={int(time.time() * 1000) - 125_000}")
    device.launch()
    due = fetch()
    check_batch(due, 1, [6902])
    assert [(i["itemId"],) for i in due[2]["data"]["items"]] == due_item
    sent(21)
    save("cold_due", {"aged_fixture_timestamp_on_disk": True, "automatic_after_cold_launch": True})

    amounts = list(range(7001, 7021))
    for amount in amounts:
        device.notice("com.icbc", "动账", f"消费{amount / 100:.2f}元")
    check_batch(fetch(), 20, amounts)
    staged(device, 0)
    sent(41)

    large_amounts = list(range(7201, 7213))
    for amount in large_amounts:
        device.notice("com.icbc", "动账", f"消费{amount / 100:.2f}元。" + "中文🧾" * 600)
    first_large = fetch()
    first_count = first_large[2]["data"]["itemCount"]
    assert 1 < first_count < len(large_amounts)
    check_batch(first_large, first_count, large_amounts[:first_count])
    staged(device, len(large_amounts) - first_count)
    resend()
    second_large = fetch()
    check_batch(second_large, len(large_amounts) - first_count, large_amounts[first_count:])
    assert all(3994 <= len(item["rawText"].encode()) <= 4000
               for row in (first_large, second_large) for item in row[2]["data"]["items"])
    sent(53)
    save("capacity", {"twentieth_item_flushed": True, "utf8_batch_counts": [first_count, len(large_amounts) - first_count],
                      "batch_bytes": [len(first_large[1]), len(second_large[1])]})

    run_sms("80.01")
    run_sms("80.02")
    staged(device, 2)
    blocked = scalar(device, "SELECT blocked FROM counters")
    device.shell("am", "force-stop", APP)
    device.shell("run-as", APP, "sqlite3", "databases/expenses.db",
                 "UPDATE staged_expenses SET rawText='fixture OTP 030828' WHERE id=(SELECT MIN(id) FROM staged_expenses)")
    device.launch()
    resend()
    safe = fetch()
    check_batch(safe, 1, [8002])
    sent(54)
    assert scalar(device, "SELECT blocked FROM counters") == blocked + 1
    assert len(server.requests()) == count
    fake_json = b'{"type":"expense.detected","data":{"rawText":"fixture OTP 030829"}}'.hex()
    device.shell("am", "force-stop", APP)
    device.shell("run-as", APP, "sqlite3", "databases/expenses.db",
                 "INSERT INTO pending_webhooks (receivedAt,sourceLabel,sourceName,originalLength,deliveryId,"
                 "payloadBytes,retryStartedAt,status,attemptCount,localTestOnly) VALUES "
                 f"({int(time.time() * 1000)},'fixture','fixture',42,'exp_fixture',X'{fake_json}',"
                 f"{int(time.time() * 1000)},'PENDING',0,1)")
    device.launch()
    wait_until(lambda: scalar(device, "SELECT blocked FROM counters") == blocked + 2, "pre-network gate")
    assert scalar(device, "SELECT count(*) FROM pending_webhooks") == 0
    assert len(server.requests()) == count
    save("second_gate", {"constructed_invalid_staging_row_removed": True, "safe_item_still_sent": True,
                         "constructed_invalid_pending_row_discarded_without_request": True})

    run_sms("81.01")
    staged(device, 1)
    device.shell("input", "keyevent", "KEYCODE_HOME")
    device.command("reboot")
    def booted():
        try:
            return device.shell("getprop", "sys.boot_completed", timeout=6).strip() == "1"
        except RuntimeError:
            return False
    wait_until(booted, "isolated AVD reboot completed", 110)
    device.shell("wm", "dismiss-keyguard")
    check_batch(fetch(175), 1, [8101])
    sent(55)
    save("reboot", {"staged_payment_sent_once_without_opening_app": True})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", type=Path, required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--apk", type=Path, default=ROOT / "auto-expense-v2.1-debug.apk")
    parser.add_argument("--resume-after-privacy", action="store_true",
                        help="resume with the same signed app and evidence on the same isolated emulator")
    parser.add_argument("--resume-visual", action="store_true",
                        help="resume visual and extended tests on the same signed app after code 09")
    args = parser.parse_args()
    assert not (args.resume_after_privacy and args.resume_visual)
    phase = "visual" if args.resume_visual else "privacy" if args.resume_after_privacy else "full"
    destination = args.evidence.resolve()
    destination.mkdir(parents=True, exist_ok=True)
    current = args.apk.resolve()
    previous = ROOT / "auto-expense-v2.0-debug.apk"
    initial = ROOT / "auto-expense-v1.0-debug.apk"
    test = PROJECT / "android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    cert = fingerprint(args.apksigner, previous)
    assert cert == fingerprint(args.apksigner, initial) == fingerprint(args.apksigner, current)
    evidence = {"avd": AVD, "sdk": 34, "signing_certificate_sha256": cert,
                "apk_sha256": hashlib.sha256(current.read_bytes()).hexdigest(), "cases": {}}
    if phase != "full":
        previous_evidence = json.loads((destination / "webhook-e2e.json").read_text(encoding="utf-8"))
        assert previous_evidence["apk_sha256"] == evidence["apk_sha256"]
        assert set(("01", "02", "03", "04", "05", "06", "07", "08")) <= previous_evidence["cases"].keys()
        evidence = previous_evidence
        if phase == "visual":
            assert {"09", "immediate", "offline"} <= evidence["cases"].keys()

    def save(name, verdict):
        evidence["cases"][name] = verdict
        (destination / "webhook-e2e.json").write_text(
            json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(f"Passed {name}", flush=True)

    old_key, new_key = secrets.token_hex(20), "whsec_fixture_" + secrets.token_hex(20)
    server = Mock(new_key, old_key)
    thread = serve(server)
    device = Device(args.adb, PORT, SERIAL)
    messaging = "com.google.android.apps.messaging"
    if phase != "full":
        assert device.command("emu", "avd", "name").splitlines()[0] == AVD
        assert device.shell("getprop", "ro.build.version.sdk").strip() == "34"
        apk_path = device.shell("pm", "path", APP).strip().removeprefix("package:")
        assert hashlib.sha256(device.binary("exec-out", "cat", apk_path)).hexdigest() == evidence["apk_sha256"]
        if phase == "privacy":
            assert scalar(device, "SELECT count(*) FROM pending_webhooks") == 0
            assert scalar(device, "SELECT count(*) FROM staged_expenses") == 0
    else:
        initial_guard(device)
    print("Starting on the dedicated API 34 emulator", flush=True)
    state = int(re.search(r"(?m)^\s*User 0: [^\r\n]*\benabled=(\d+)\b",
                          device.shell("dumpsys", "package", messaging))[1])
    try:
        if state in (0, 1):
            device.shell("pm", "disable-user", "--user", "0", messaging)
        if phase != "full":
            device.shell("cmd", "deviceidle", "whitelist", "+" + APP)
            address = f"http://10.0.2.2:{server.server_address[1]}{MAUS_PATH}"
            if phase == "visual":
                device.ui("testWebhook", protocol="OpenMausBot", address=address, signingSecret=new_key,
                          expected="测试推送已送达冥冥")
                device.launch()
                remaining = "SELECT (SELECT count(*) FROM pending_webhooks) + (SELECT count(*) FROM staged_expenses)"
                if scalar(device, remaining):
                    click_retry(device)
                    wait_until(lambda: scalar(device, remaining) == 0, "previous visual fixture reconciled")
                assert sum(row[2]["type"] == "expense.test" for row in server.requests()) == 1
                save("resume-visual", {"same_installed_apk_sha256": True, "previous_fixture_reconciled": True})
            else:
                device.ui("configureMausV21", address=address, signingSecret=new_key,
                          sent=str(scalar(device, "SELECT sent FROM counters")))
                device.launch()
                assert await_request(server, 1)[2]["type"] == "expense.test"
                save("resume", {"same_installed_apk_sha256": True, "mock_reconfigured_with_synthetic_key": True})
        else:
            device.install(current, "-g")
            device.install(test, "-r")
            device.ui("verifyV21Defaults")
            save("fresh-install", {"openbot_selected": True, "fixed_two_minute_profile_selected": True})
            assert "Success" in device.command("uninstall", APP)
            device.install(previous, "-g")
            device.install(test, "-r")
            device.shell("cmd", "notification", "allow_listener", LISTENER)
            device.shell("cmd", "deviceidle", "whitelist", "+" + APP)
            old_address = f"http://10.0.2.2:{server.server_address[1]}/hook"
            device.ui("testWebhook", address=old_address, signingSecret=old_key, expected="测试推送已送达冥冥")
            device.launch()
            device.sms("95588", "工行尾号5983消费41.01元")
            device.sms("95588", "工行消费41元，安全码752603")
            wait_until(lambda: device.dbc("SELECT sent,blocked FROM counters") == [(1, 1)], "v2.0 seeded state")
            assert len(server.requests()) == 2
            server.respond(401)
            device.sms("95588", "工行尾号5983消费41.02元")
            old_pending = await_request(server, 3)
            assert old_pending[4] == 401
            next_status_v2 = lambda: device.dbc("SELECT deliveryId FROM pending_webhooks WHERE status = 'FAILED_AUTH'")
            wait_until(next_status_v2, "v2.0 authenticated-failure queue persisted")
            before = device.dbc("SELECT id,receivedAt,status FROM send_history ORDER BY id")
            fingerprints = device.dbc("SELECT fingerprint,firstSeenAtEpochMs FROM dedup_cache ORDER BY fingerprint")
            assert device.dbc("PRAGMA user_version") == [(2,)]
            device.install(current, "-r")
            device.launch()
            wait_until(lambda: device.dbc("PRAGMA user_version") == [(3,)], "migrated v3 database")
            assert device.dbc("SELECT sent,blocked FROM counters") == [(1, 1)]
            assert device.dbc("SELECT id,receivedAt,status FROM send_history ORDER BY id") == before
            assert device.dbc("SELECT fingerprint,firstSeenAtEpochMs FROM dedup_cache ORDER BY fingerprint") == fingerprints
            assert device.dbc("SELECT deliveryId,itemCount,nextRetryAt,payloadBytes FROM pending_webhooks") == [
                (old_pending[0], 1, 0, old_pending[1])
            ]
            server.respond()
            click_retry(device)
            retried = await_request(server, 4)
            assert retried[:2] == old_pending[:2] and retried[3:5] == ("openbot_hmac", 202)
            wait_until(lambda: scalar(device, "SELECT sent FROM counters") == 2, "legacy pending sent after upgrade")
            device.assert_listener_granted()
            device.wait_for_listener_binding()
            save("07-upgrade", {"previous_history_and_fingerprints_retained": True,
                                "previous_pending_raw_body_and_key_retained_and_delivered": True})
        cases(device, server, old_key, new_key, save, destination, phase)
        evidence["all_executed_cases_passed"] = True
        save("cleanup", {"mock_binding": "localhost", "instrumentation_apk": True})
    finally:
        stop(server, thread)
        device.shell("rm", "-f", "/data/local/tmp/autoexpense-v21-acceptance.xml")
        device.shell("cmd", "deviceidle", "whitelist", "-" + APP)
        if state in (0, 1):
            device.shell("pm", "default-state" if state == 0 else "enable", "--user", "0", messaging)


if __name__ == "__main__":
    main()
