#!/usr/bin/env python3
"""
Receives CaramelAI Android log chunks over HTTP and appends them under server/logs/android/.
Started alongside llama-server (see start-server.bat). Requires Python 3.8+ (stdlib only).
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Optional

MAX_BODY_BYTES = 512 * 1024
SAFE_ID = re.compile(r"[^A-Za-z0-9._-]+")


def sanitize_device_id(raw: str) -> str:
    cleaned = SAFE_ID.sub("_", (raw or "unknown").strip())[:64]
    return cleaned or "unknown"


class Handler(BaseHTTPRequestHandler):
    api_key: str = ""
    log_dir: Path = Path(".")

    def log_message(self, format: str, *args) -> None:  # noqa: A003
        sys.stderr.write("%s - - [%s] %s\n" % (self.address_string(), self.log_date_time_string(), format % args))

    def do_GET(self) -> None:  # noqa: N802
        if self.path.rstrip("/") == "/health":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"status":"ok","service":"caramel-log-receiver"}')
            return
        self.send_error(404)

    def do_POST(self) -> None:  # noqa: N802
        if self.path.rstrip("/") != "/v1/client-logs":
            self.send_error(404)
            return
        auth = self.headers.get("Authorization", "")
        expected = f"Bearer {self.api_key}" if self.api_key else ""
        if self.api_key and auth != expected:
            self.send_error(401, "Invalid API key")
            return
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0 or length > MAX_BODY_BYTES:
            self.send_error(413 if length > MAX_BODY_BYTES else 400, "Bad body size")
            return
        raw = self.rfile.read(length)
        try:
            payload = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self.send_error(400, "Invalid JSON")
            return
        device_id = sanitize_device_id(str(payload.get("deviceId", "unknown")))
        chunk = payload.get("chunk")
        if not isinstance(chunk, str) or not chunk:
            self.send_error(400, "Missing chunk")
            return
        device_label = str(payload.get("device", "")).strip()
        session = payload.get("sessionPid")
        Handler.log_dir.mkdir(parents=True, exist_ok=True)
        log_path = Handler.log_dir / f"{device_id}.log"
        with log_path.open("a", encoding="utf-8", newline="\n") as out:
            if log_path.stat().st_size == 0 and device_label:
                out.write(f"# device={device_label} deviceId={device_id}\n")
            if session is not None:
                out.write(f"# upload sessionPid={session} clientOffset={payload.get('offset')}\n")
            out.write(chunk)
            if not chunk.endswith("\n"):
                out.write("\n")
        self.send_response(204)
        self.end_headers()


def main() -> int:
    parser = argparse.ArgumentParser(description="CaramelAI Android log receiver")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8082)
    parser.add_argument("--api-key", default="caramel-local-key")
    parser.add_argument("--dir", type=Path, required=True, help="Directory for android/*.log")
    args = parser.parse_args()
    Handler.api_key = args.api_key
    Handler.log_dir = args.dir.resolve()
    Handler.log_dir.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(
        f"CaramelAI log receiver on http://{args.host}:{args.port} "
        f"-> {Handler.log_dir}",
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("Shutting down.", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())