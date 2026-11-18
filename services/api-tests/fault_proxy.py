"""Прозрачный HTTP-прокси для адресных сбоев зависимостей в API-тестах."""

import json
import re
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TARGETS = {
    "cms": "http://card-management:8080",
    "auth": "http://authorization:8080",
    "switch": "http://switch:8080",
    "logger": "http://transaction-logger:8080",
}
RULES = []
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def handle_request(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = []
            while True:
                length = int(self.rfile.readline().split(b";", 1)[0], 16)
                if length == 0:
                    while self.rfile.readline().strip():
                        pass
                    break
                chunks.append(self.rfile.read(length))
                self.rfile.read(2)
            body = b"".join(chunks)
        else:
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path == "/health" and not getattr(self.server, "target", None):
            return self.respond(200, b'{"status":"ok"}')
        if self.path == "/__rules":
            with LOCK:
                if self.command == "POST":
                    RULES.append(json.loads(body))
                if self.command == "DELETE":
                    RULES.clear()
            return self.respond(200, b'{"status":"ok"}')

        target = getattr(self.server, "target", None)
        if target:
            path = self.path
        else:
            target, _, path = self.path.lstrip("/").partition("/")
            path = "/" + path
        if target not in TARGETS:
            return self.respond(404, b'{"error":"unknown target"}')
        with LOCK:
            rule = next((r for r in reversed(RULES)
                         if r["target"] == target
                         and r.get("method", self.command) == self.command
                         and re.fullmatch(r["path"], path)), None)
        if rule and rule.get("disconnect"):
            self.close_connection = True
            return
        if rule and "status" in rule:
            return self.respond(rule["status"], json.dumps(rule.get("body", {})).encode())

        headers = {k: v for k, v in self.headers.items()
                   if k.lower() not in ("host", "connection", "content-length", "accept-encoding", "transfer-encoding")}
        request = urllib.request.Request(TARGETS[target] + path, data=body or None,
                                         headers=headers, method=self.command)
        try:
            response = urllib.request.urlopen(request, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        except (urllib.error.URLError, TimeoutError) as error:
            return self.respond(503, json.dumps({"error": "upstream unavailable",
                                                "target": target, "message": str(error)}).encode())
        with response:
            content = response.read()
            if rule and "overrides" in rule:
                value = json.loads(content)
                value.update(rule["overrides"])
                content = json.dumps(value).encode()
            self.respond(response.status, content, response.headers.get("Content-Type", "application/json"), response.headers)

    def respond(self, status, body, content_type="application/json", headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for name, value in (headers.items() if headers else []):
            if name.lower() not in ("content-type", "content-length", "transfer-encoding", "connection", "server", "date"):
                self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)

    do_GET = handle_request
    do_POST = handle_request
    do_PATCH = handle_request
    do_DELETE = handle_request
    do_PUT = handle_request


for target_name, port in {"cms": 8081, "switch": 8082, "auth": 8083, "logger": 8088}.items():
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    server.target = target_name
    threading.Thread(target=server.serve_forever, daemon=True).start()

ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
