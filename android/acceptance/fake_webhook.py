"""Strict local OpenBot Webhook fixture. Never retain secrets or requests on disk."""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import threading
import time

DELIVERY = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")
SOURCE_LABELS = {
    "sms": "银行短信", "bank_app": "银行App动账",
    "wechat_pay": "微信支付通知", "alipay": "支付宝消费通知",
}
BEIJING = "%Y-%m-%d %H:%M:%S"


def validate_body(raw: bytes) -> dict:
    body = json.loads(raw.decode("utf-8", errors="strict"))
    assert isinstance(body, dict) and set(body) == {"type", "occurredAt", "data"}
    instant = datetime.strptime(body["occurredAt"], "%Y-%m-%dT%H:%M:%SZ")
    # Asia/Shanghai is UTC+8 for the current fixture timestamps.
    local = (instant + timedelta(hours=8)).strftime(BEIJING)
    data = body["data"]
    if body["type"] == "expense.test":
        assert data == {"message": "connectivity_check", "sentAt": local}
    else:
        assert body["type"] == "expense.detected"
        assert set(data) == {"sourceType", "sourceLabel", "sender", "title", "receivedAt",
                             "direction", "amountCents", "rawText"}
        assert data["sourceLabel"] == SOURCE_LABELS[data["sourceType"]]
        assert isinstance(data["sender"], str) and data["sender"]
        assert isinstance(data["title"], str) and (data["sourceType"] != "sms" or not data["title"])
        assert data["receivedAt"] == local
        assert data["direction"] in {"INFLOW", "OUTFLOW", "UNKNOWN"}
        cents = data["amountCents"]
        assert cents is None or (type(cents) is int and 0 < cents < 2**63)
        assert isinstance(data["rawText"], str) and data["rawText"]
    return body


@dataclass(frozen=True)
class Request:
    delivery: str
    timestamp: int
    signature: str
    raw: bytes
    body: dict
    status: int


class WebhookSink(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, secret: str) -> None:
        super().__init__(("127.0.0.1", 0), Handler)
        self._secret = secret.encode("utf-8")
        self._requests: list[Request] = []
        self._accepted: dict[str, bytes] = {}
        self._failures = 0
        self._response = 202
        self._lock = threading.Lock()

    @property
    def port(self) -> int:
        return self.server_address[1]

    def set_response(self, code: int) -> None:
        with self._lock:
            self._response = code

    def requests(self) -> list[Request]:
        with self._lock:
            assert self._failures == 0, "Local Webhook observed a rejected signature or envelope"
            return self._requests[:]

    def reject(self) -> None:
        with self._lock:
            self._failures += 1

    def accept(self, delivery: str, timestamp: int, signature: str, raw: bytes, body: dict) -> int:
        prefix = f"{timestamp}.{delivery}.".encode("utf-8")
        expected = "sha256=" + hmac.digest(self._secret, prefix + raw, hashlib.sha256).hex()
        assert hmac.compare_digest(expected, signature)
        with self._lock:
            status = self._response
            if status == 202 and delivery in self._accepted:
                assert self._accepted[delivery] == raw
                status = 200
            if status in (202, 200):
                self._accepted[delivery] = raw
            self._requests.append(Request(delivery, timestamp, signature, raw, body, status))
            return status


class Handler(BaseHTTPRequestHandler):
    def log_message(self, _format, *args) -> None:
        pass

    def unique_header(self, key: str) -> str:
        values = self.headers.get_all(key)
        assert values and len(values) == 1
        return values[0]

    def do_POST(self) -> None:
        try:
            assert self.path == "/hook"
            assert self.unique_header("Content-Type").lower() == "application/json; charset=utf-8"
            count = int(self.unique_header("Content-Length"))
            assert 0 < count <= 65_536
            timestamp = self.unique_header("x-openbot-timestamp")
            assert re.fullmatch(r"[0-9]+", timestamp)
            delivery = self.unique_header("x-openbot-delivery-id")
            assert DELIVERY.fullmatch(delivery)
            signature = self.unique_header("x-openbot-signature")
            assert re.fullmatch(r"sha256=[0-9a-f]{64}", signature)
            assert abs(int(time.time()) - int(timestamp)) <= 300
            self.connection.settimeout(4)
            raw = self.rfile.read(count)
            assert len(raw) == count
            status = self.server.accept(delivery, int(timestamp), signature, raw, validate_body(raw))
        except (AssertionError, OSError, ValueError, TypeError, KeyError, UnicodeError):
            self.server.reject()
            status = 400
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()
