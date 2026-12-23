#!/usr/bin/env python3
"""Serve fictional API responses over HTTPS for the standalone consumer test."""

import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
import ssl
import sys


class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        auth = self.headers.get("Authorization", "")
        expected = "Bearer " + os.environ["SCS_FIXTURE_TOKEN"]
        if not hmac.compare_digest(auth, expected):
            self.respond(401)
        elif self.path == "/v1/me":
            self.respond(200, "application/json", json.dumps({
                "id": None, "integrator": "Test Integrator", "role": "READER",
                "expiresAt": "2099-01-01T00:00:00Z", "allowedNames": ["demo", "war_demo"],
            }).encode())
        elif self.path == "/v1/secrets/demo":
            self.respond(200, "application/octet-stream", os.environ["SCS_FIXTURE_VALUE"].encode())
        elif self.path == "/v1/secrets/war_demo":
            self.respond(200, "application/octet-stream", ("war-" + os.environ["SCS_FIXTURE_VALUE"]).encode())
        elif self.path == "/v1/secrets/bad_type":
            self.respond(200, "text/plain", b"fictional")
        else:
            self.respond(403)

    def respond(self, status, media_type=None, data=b""):
        self.send_response(status)
        if media_type:
            self.send_header("Content-Type", media_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


with HTTPServer(("127.0.0.1", 0), Fixture) as server:
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(sys.argv[1], sys.argv[2])
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    print(server.server_port, flush=True)
    server.serve_forever()
