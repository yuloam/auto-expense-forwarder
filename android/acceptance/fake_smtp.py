"""Loopback-only SMTP sink for simulated app acceptance. It never forwards mail."""
from __future__ import annotations

import argparse
import base64
import binascii
import email
import hmac
import socketserver
import threading
from email import policy


class SmtpHandler(socketserver.StreamRequestHandler):
    timeout = 25

    def reply(self, line: bytes) -> None:
        self.wfile.write(line + b"\r\n")

    def handle(self) -> None:
        authenticated = False
        self.reply(b"220 local acceptance SMTP")
        while line := self.rfile.readline(65536):
            words = line.rstrip(b"\r\n").split(maxsplit=1)
            if not words:
                self.reply(b"500 Invalid command")
                continue
            command = words[0].upper()
            argument = words[1] if len(words) == 2 else b""
            if command == b"EHLO":
                self.reply(b"250-local acceptance")
                self.reply(b"250 AUTH PLAIN LOGIN")
            elif command == b"AUTH":
                authenticated = self.authenticate(argument)
                self.reply(b"235 Authentication successful" if authenticated else b"535 Authentication rejected")
            elif command in (b"MAIL", b"RCPT"):
                self.reply(b"250 OK" if authenticated else b"530 Authentication required")
            elif command == b"DATA" and authenticated:
                self.reply(b"354 End data with a dot")
                lines = []
                length = 0
                while part := self.rfile.readline(65536):
                    if part == b".\r\n":
                        with self.server.lock:
                            self.server.messages.append(b"".join(lines))
                        self.reply(b"250 Accepted")
                        break
                    length += len(part)
                    if length > 1_048_576:
                        self.reply(b"552 Message too large")
                        return
                    lines.append(part[1:] if part.startswith(b"..") else part)
            elif command == b"QUIT":
                self.reply(b"221 Bye")
                return
            elif command in (b"RSET", b"NOOP"):
                self.reply(b"250 OK")
            else:
                self.reply(b"500 Unknown command")

    def authenticate(self, argument: bytes) -> bool:
        fields = argument.split()
        if not fields:
            return False
        try:
            if fields[0].upper() == b"PLAIN":
                if len(fields) == 1:
                    self.reply(b"334 ")
                payload = fields[1] if len(fields) > 1 else self.rfile.readline(4096).strip()
                _, sender, code = base64.b64decode(payload, validate=True).split(b"\x00")
            elif fields[0].upper() == b"LOGIN":
                if len(fields) == 1:
                    self.reply(b"334 VXNlcm5hbWU6")
                payload = fields[1] if len(fields) > 1 else self.rfile.readline(4096).strip()
                sender = base64.b64decode(payload, validate=True)
                self.reply(b"334 UGFzc3dvcmQ6")
                code = base64.b64decode(self.rfile.readline(4096).strip(), validate=True)
            else:
                return False
        except (binascii.Error, ValueError):
            return False
        valid_code = self.server.code is None or hmac.compare_digest(self.server.code, code)
        return not self.server.reject_auth and sender == b"123456789@qq.com" and len(code) == 16 and valid_code


class SmtpSink(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, port: int = 0, code: bytes | None = None) -> None:
        super().__init__(("127.0.0.1", port), SmtpHandler)
        self.code = code
        self.reject_auth = False
        self.messages: list[bytes] = []
        self.lock = threading.Lock()

    @property
    def port(self) -> int:
        return self.server_address[1]

    def parsed(self) -> list[email.message.EmailMessage]:
        with self.lock:
            return [email.message_from_bytes(raw, policy=policy.default) for raw in self.messages]

    def handle_error(self, request, client_address) -> None:
        # A broken connection is normal during failure testing. Never print a session.
        pass


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=2525)
    parser.add_argument("--reject-auth", action="store_true")
    options = parser.parse_args()
    with SmtpSink(options.port) as sink:
        sink.reject_auth = options.reject_auth
        print(f"Listening on 127.0.0.1:{sink.port}", flush=True)
        try:
            sink.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            print(f"Captured {len(sink.parsed())} message(s).", flush=True)
