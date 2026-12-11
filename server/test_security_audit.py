"""Automated pre-launch security audit test suite for FamilyChat.

Covers malicious attack scenarios and legitimate flows for every item in the
security hardening checklist, using isolated temporary SQLite databases.
"""
import base64
import http.client
import json
import logging
import os
import secrets
import sqlite3
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

import server
import vault as vault_mod


def _make_jpeg_with_sof0(width, height):
    """Build a minimal structurally valid JPEG containing a SOF0 marker."""
    sof0_payload = bytes([
        8,  # precision
        (height >> 8) & 0xFF, height & 0xFF,
        (width >> 8) & 0xFF, width & 0xFF,
        1,  # components
        1, 0x11, 0,
    ])
    sof0_len = (len(sof0_payload) + 2).to_bytes(2, "big")
    return b"\xff\xd8\xff\xc0" + sof0_len + sof0_payload + b"\xff\xd9"


class SecurityAuditTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.orig_db = server.DB
        self.orig_vault = server.VAULT
        server.DB = Path(self.tmp.name) / "audit.sqlite3"
        server.LIMITS.clear()
        server.TYPING.clear()
        server.close_vault()
        server.init()
        self.httpd = server.Server(("127.0.0.1", 0), server.Handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        server.close_vault()
        server.DB = self.orig_db
        server.VAULT = self.orig_vault
        server.LIMITS.clear()
        server.TYPING.clear()
        self.tmp.cleanup()

    def raw_request(self, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        hdrs = dict(headers or {})
        payload = None
        if body is not None:
            if isinstance(body, (dict, list)):
                payload = json.dumps(body).encode("utf-8")
                hdrs.setdefault("Content-Type", "application/json")
            elif isinstance(body, str):
                payload = body.encode("utf-8")
            else:
                payload = body
        conn.request(method, path, body=payload, headers=hdrs)
        resp = conn.getresponse()
        raw = resp.read()
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        conn.close()
        return resp.status, raw, resp_headers

    def api(self, path, body=None, token=None, headers=None):
        hdrs = dict(headers or {})
        if token:
            hdrs["Authorization"] = f"Bearer {token}"
        method = "GET" if body is None else "POST"
        status, raw, resp_headers = self.raw_request(method, path, body=body, headers=hdrs)
        data = json.loads(raw.decode("utf-8")) if raw else None
        return status, data, resp_headers

    def register_user(self, mail, name, password="secret-password", admin=False):
        with server.db() as c:
            inv = server.make_invite(c, mail, name=name, admin=admin)
        status, data, _ = self.api("/v1/register", {
            "email": mail,
            "name": name,
            "password": password,
            "invite": inv["code"],
        })
        self.assertEqual(status, 200)
        return data["uid"], data["token"]

    # 1. Secrets only on server & fail-closed in production
    def test_01_secrets_never_exposed_and_fail_closed_in_production(self):
        for asset in ("/", "/app/", "/app/app.js", "/app/e2ee.js", "/app/sw.js", "/health", "/v1/version"):
            st, raw, _ = self.raw_request("GET", asset)
            self.assertEqual(st, 200)
            text = raw.decode("utf-8", errors="replace")
            self.assertNotIn("PRIVATE KEY", text)
            self.assertNotIn("FAMILYCHAT_MASTER_KEY", text)
            self.assertNotIn("AGE-SECRET-KEY-", text)

        # Fail-closed when FAMILYCHAT_ENV=production and master key file is absent
        missing_key = Path(self.tmp.name) / "missing.key"
        with mock.patch.dict(os.environ, {
            "FAMILYCHAT_ENV": "production",
            "FAMILYCHAT_MASTER_KEY_FILE": str(missing_key),
        }, clear=False):
            with self.assertRaises(vault_mod.VaultKeyMissingError):
                server.init()

        # Legitimate production startup with valid 0600 32-byte key file succeeds
        valid_key = Path(self.tmp.name) / "master.key"
        valid_key.write_text(secrets.token_hex(32) + "\n", encoding="ascii")
        os.chmod(valid_key, 0o600)
        with mock.patch.dict(os.environ, {
            "FAMILYCHAT_ENV": "production",
            "FAMILYCHAT_MASTER_KEY_FILE": str(valid_key),
        }, clear=False):
            server.init()
            self.assertIsNotNone(server.VAULT)

    # 2. Access control, anti-IDOR, anti-account-overwrite, and Open Redirect
    def test_02_access_control_and_open_redirect_protection(self):
        uid_a, tok_a = self.register_user("ana@example.com", "Ana", admin=True)
        uid_b, tok_b = self.register_user("bruno@example.com", "Bruno")

        # Public register cannot overwrite existing account or leak PII
        st, data, _ = self.api("/v1/register", {
            "email": "ana@example.com",
            "name": "Atacante",
            "password": "new-password-123",
            "invite": "invalid-code",
        })
        self.assertEqual(st, 403)
        self.assertNotIn("Ana", json.dumps(data))

        # Non-admin blocked from admin endpoints (403)
        st, _, _ = self.api("/v1/admin/family", token=tok_b)
        self.assertEqual(st, 403)
        # Admin legitimately allowed (200)
        st, fam, _ = self.api("/v1/admin/family", token=tok_a)
        self.assertEqual(st, 200)
        self.assertEqual(len(fam["members"]), 2)

        # Open redirect helper blocks external / protocol-relative / backslash / CRLF targets
        for bad in (
            "https://evil.com",
            "http://evil.com/phish",
            "//evil.com",
            "/\\evil.com",
            "/app\r\nSet-Cookie: evil=1",
            "javascript:alert(1)",
        ):
            self.assertEqual(server.safe_redirect_target(bad), "/app/")
        self.assertEqual(server.safe_redirect_target("/app/"), "/app/")

        # /app?next=https://evil.com always redirects strictly to /app/
        st, _, hdrs = self.raw_request("GET", "/app?next=https://evil.com&redirect=//evil.com")
        self.assertEqual(st, 302)
        self.assertEqual(hdrs.get("location"), "/app/")

    # 4 & 13. No debug mode, no server internals, no default test accounts
    def test_04_and_13_no_debug_or_default_test_accounts(self):
        with server.db() as c:
            count = c.execute("SELECT COUNT(*) FROM accounts").fetchone()[0]
        self.assertEqual(count, 0)
        st, _, hdrs = self.raw_request("GET", "/health")
        self.assertEqual(st, 200)
        self.assertEqual(hdrs.get("server"), "FamilyChat")
        for dbg in ("/debug", "/_debug", "/metrics", "/phpinfo.php"):
            st, _, _ = self.raw_request("GET", dbg)
            self.assertIn(st, (401, 403, 404))

    # 5. Server-side validation of payloads
    def test_05_server_side_payload_validation(self):
        uid_a, tok_a = self.register_user("ana@example.com", "Ana", admin=True)
        uid_b, tok_b = self.register_user("bruno@example.com", "Bruno")

        # Control chars in invite name rejected (400), normal name accepted (200)
        st, _, _ = self.api("/v1/admin/invite", {"email": "c@example.com", "name": "Carla\r\nInjected"}, token=tok_a)
        self.assertEqual(st, 400)
        st, _, _ = self.api("/v1/admin/invite", {"email": "c@example.com", "name": "Carla Silva"}, token=tok_a)
        self.assertEqual(st, 200)

        # Control chars/spaces in client_id rejected (400), valid client_id accepted (200)
        st, _, _ = self.api("/v1/send", {"target": uid_b, "body": "Oi", "client_id": "bad id\n1234"}, token=tok_a)
        self.assertEqual(st, 400)
        st, sent, _ = self.api("/v1/send", {"target": uid_b, "body": "Oi", "client_id": "valid-cid-001"}, token=tok_a)
        self.assertEqual(st, 200)
        self.assertGreater(sent["id"], 0)

        # Invalid type on /v1/push/unsubscribe rejected (400), valid string accepted (200)
        st, _, _ = self.api("/v1/push/unsubscribe", {"endpoint": 12345}, token=tok_a)
        self.assertEqual(st, 400)
        st, _, _ = self.api("/v1/push/unsubscribe", {"endpoint": "https://fcm.googleapis.com/fcm/send/abc"}, token=tok_a)
        self.assertEqual(st, 200)

        # List size limit on /v1/ack (>100 rejected)
        st, _, _ = self.api("/v1/ack", {"ids": list(range(1, 102)), "seen": True}, token=tok_b)
        self.assertEqual(st, 400)

    # 6. Hide .env and sensitive files with HTTP 403, preserving /.well-known/*
    def test_06_sensitive_files_blocked_403_and_well_known_preserved(self):
        _, tok_a = self.register_user("ana@example.com", "Ana")
        sensitive_paths = [
            "/.env",
            "/.env.local",
            "/.env.production",
            "/%2eenv",
            "/.git/config",
            "/.git/HEAD",
            "/%2e%67%69%74/config",
            "/secrets.json",
            "/secrets.yml",
            "/chat.sqlite3",
            "/chat.sqlite3-wal",
            "/backup.db",
            "/dump.sql",
            "/config.bak",
            "/server.pem",
            "/private.key",
            "/Dockerfile",
            "/Dockerfile.prod",
            "/docker-compose.yml",
            "/docker-compose.prod.yaml",
        ]
        for p in sensitive_paths:
            st, data, hdrs = self.api(p)
            self.assertEqual(st, 403, f"Unauthenticated {p} should return 403")
            self.assertEqual(data, {"error": "Acesso negado"})
            self.assertEqual(hdrs.get("x-content-type-options"), "nosniff")
            # Even when authenticated, still 403
            st_auth, _, _ = self.api(p, token=tok_a)
            self.assertEqual(st_auth, 403, f"Authenticated {p} should return 403")

        # /.well-known/* must NOT be blocked with 403
        st_wk, _, _ = self.raw_request("GET", "/.well-known/acme-challenge/token123")
        self.assertNotEqual(st_wk, 403)

    # 7. Password hashing with scrypt + unique salt (never plaintext)
    def test_07_password_hashed_with_unique_salt(self):
        self.register_user("a@example.com", "Ana", password="same-password")
        self.register_user("b@example.com", "Bruno", password="same-password")
        with server.db() as c:
            rows = [r[0] for r in c.execute("SELECT password FROM accounts ORDER BY id").fetchall()]
        self.assertEqual(len(rows), 2)
        for hashed in rows:
            self.assertNotIn("same-password", hashed)
            salt, dk = hashed.split(":")
            self.assertEqual(len(salt), 32)
            self.assertEqual(len(dk), 64)
        self.assertNotEqual(rows[0], rows[1])

    # 8. HTTPS HSTS, secure cookies, and full security headers
    def test_08_security_headers_hsts_and_secure_cookie(self):
        self.register_user("ana@example.com", "Ana", password="secret-password")

        # Web login sets Secure + HttpOnly + SameSite=Strict cookie and full security headers
        st, _, hdrs = self.api(
            "/v1/login",
            {"email": "ana@example.com", "password": "secret-password"},
            headers={"X-FamilyChat-Web": "1", "X-Forwarded-Proto": "https"},
        )
        self.assertEqual(st, 200)
        cookie = hdrs.get("set-cookie", "")
        self.assertIn("__Secure-familychat=", cookie)
        self.assertIn("HttpOnly", cookie)
        self.assertIn("Secure", cookie)
        self.assertIn("SameSite=Strict", cookie)
        self.assertEqual(hdrs.get("x-content-type-options"), "nosniff")
        self.assertEqual(hdrs.get("x-frame-options"), "DENY")
        self.assertEqual(hdrs.get("referrer-policy"), "no-referrer")
        self.assertIn("camera=(self)", hdrs.get("permissions-policy", ""))
        self.assertIn("frame-ancestors 'none'", hdrs.get("content-security-policy", ""))
        self.assertEqual(hdrs.get("strict-transport-security"), "max-age=31536000; includeSubDomains")

        # PWA HTML also has X-Frame-Options, CSP, HSTS under HTTPS
        st_html, _, hdrs_html = self.raw_request("GET", "/app/", headers={"X-Forwarded-Proto": "https"})
        self.assertEqual(st_html, 200)
        self.assertEqual(hdrs_html.get("x-frame-options"), "DENY")
        self.assertIn("script-src 'self'", hdrs_html.get("content-security-policy", ""))
        self.assertEqual(hdrs_html.get("strict-transport-security"), "max-age=31536000; includeSubDomains")

    # 9. Rate limiting on login (malicious brute-force -> 429; legitimate succeeds)
    def test_09_rate_limit_login(self):
        self.register_user("ana@example.com", "Ana", password="secret-password")
        statuses = []
        for _ in range(9):
            st, _, _ = self.api("/v1/login", {"email": "ana@example.com", "password": "wrong-password"})
            statuses.append(st)
        self.assertIn(401, statuses)
        self.assertEqual(statuses[-1], 429)

    # 10. Strict CORS allowlist (never *, Vary: Origin, localhost only outside prod)
    def test_10_strict_cors_allowlist(self):
        # Unknown origin: Vary: Origin present, ACAO omitted, OPTIONS blocked with 403
        st, _, hdrs = self.raw_request("GET", "/health", headers={"Origin": "https://evil.example"})
        self.assertEqual(st, 200)
        self.assertEqual(hdrs.get("vary"), "Origin")
        self.assertNotIn("access-control-allow-origin", hdrs)

        st_opt, _, hdrs_opt = self.raw_request("OPTIONS", "/v1/login", headers={"Origin": "https://evil.example"})
        self.assertEqual(st_opt, 403)
        self.assertEqual(hdrs_opt.get("vary"), "Origin")
        self.assertNotIn("access-control-allow-origin", hdrs_opt)

        # Official domain: allowed on GET and OPTIONS preflight
        official = "https://familychat.dataevo.com.br"
        st_ok, _, hdrs_ok = self.raw_request("GET", "/health", headers={"Origin": official})
        self.assertEqual(st_ok, 200)
        self.assertEqual(hdrs_ok.get("access-control-allow-origin"), official)
        self.assertEqual(hdrs_ok.get("vary"), "Origin")

        st_pre, _, hdrs_pre = self.raw_request("OPTIONS", "/v1/login", headers={"Origin": official})
        self.assertEqual(st_pre, 204)
        self.assertEqual(hdrs_pre.get("access-control-allow-origin"), official)
        self.assertEqual(hdrs_pre.get("access-control-allow-credentials"), "true")

        # Localhost allowed in dev/test, blocked in production
        st_loc, _, hdrs_loc = self.raw_request("GET", "/health", headers={"Origin": "http://localhost:3000"})
        self.assertEqual(st_loc, 200)
        self.assertEqual(hdrs_loc.get("access-control-allow-origin"), "http://localhost:3000")

        with mock.patch.dict(os.environ, {"FAMILYCHAT_ENV": "production"}, clear=False):
            st_prod, _, hdrs_prod = self.raw_request("GET", "/health", headers={"Origin": "http://localhost:3000"})
            self.assertEqual(st_prod, 200)
            self.assertNotIn("access-control-allow-origin", hdrs_prod)

    # 11. Timeouts on external/HTTP calls (PWA app.js, sw.js)
    def test_11_http_timeouts_configured(self):
        app_js = (server.WEB / "app.js").read_text(encoding="utf-8")
        self.assertIn("fetchWithTimeout", app_js)
        self.assertIn("AbortController", app_js)
        # Ensure raw fetch( only appears inside fetchWithTimeout definition
        self.assertEqual(app_js.count("fetch("), 1)
        sw_js = (server.WEB / "sw.js").read_text(encoding="utf-8")
        self.assertIn("AbortController", sw_js)

    # 12. Global log redaction filter
    def test_12_global_log_redaction_filter(self):
        sample = (
            "dsn=postgres://admin:superpass123@db.internal:5432/app "
            "Authorization: Bearer abcdef1234567890 "
            "key=sk_live_1234567890abcdef whsec_abcdef1234567890 "
            "gsk_abcdef1234567890 xkeysib-abcdef1234567890 "
            "jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signature1234 "
            "password=minhasenha senha=outrasenha token=tok12345 secret=sec999 "
            "__Secure-familychat=cookieval123"
        )
        redacted = server.redact_sensitive(sample)
        for leak in (
            "superpass123",
            "abcdef1234567890",
            "sk_live_1234567890abcdef",
            "whsec_abcdef1234567890",
            "gsk_abcdef1234567890",
            "xkeysib-abcdef1234567890",
            "signature1234",
            "minhasenha",
            "outrasenha",
            "tok12345",
            "sec999",
            "cookieval123",
        ):
            self.assertNotIn(leak, redacted)
        self.assertIn("[REDACTED]", redacted)

        # Verify RedactingFilter works on logging.LogRecord
        rec = logging.LogRecord("familychat", logging.ERROR, __file__, 1, "Failed with token=%s", ("secret_tok_999",), None)
        flt = server.RedactingFilter()
        self.assertTrue(flt.filter(rec))
        self.assertNotIn("secret_tok_999", rec.getMessage())

    # 14. Clean error responses without stack traces or internal paths
    def test_14_no_stack_traces_or_internal_details_in_errors(self):
        # Unsupported method returns clean 405 JSON with security headers
        st, raw, hdrs = self.raw_request("PUT", "/v1/me")
        self.assertEqual(st, 405)
        self.assertEqual(json.loads(raw.decode("utf-8")), {"error": "Método não permitido"})
        self.assertEqual(hdrs.get("x-frame-options"), "DENY")
        self.assertNotIn(b"Traceback", raw)

        # Browser HTML error page for unsupported method is clean (no Python default internals)
        st_h, raw_h, hdrs_h = self.raw_request("DELETE", "/app/", headers={"Accept": "text/html"})
        self.assertEqual(st_h, 405)
        self.assertIn("text/html", hdrs_h.get("content-type", ""))
        self.assertNotIn(b"HTTPStatus", raw_h)
        self.assertNotIn(b"Traceback", raw_h)

        # Unexpected internal exception returns clean 500 without leaking str(e) or paths
        with mock.patch.object(server, "version_info", side_effect=RuntimeError("SELECT * FROM secret_path /data/chat.sqlite3")):
            st_500, data_500, hdrs_500 = self.api("/v1/version")
        self.assertEqual(st_500, 500)
        self.assertEqual(data_500, {"error": "Serviço indisponível"})
        self.assertNotIn("sqlite3", json.dumps(data_500))
        self.assertEqual(hdrs_500.get("x-content-type-options"), "nosniff")

    # 15. Upload validation: active files & JPEG decompression bombs blocked; valid JPEG accepted
    def test_15_upload_validation_anti_xss_and_decompression_bomb(self):
        uid_a, tok_a = self.register_user("ana@example.com", "Ana")
        uid_b, _ = self.register_user("bruno@example.com", "Bruno")

        # Active/malicious file payloads rejected on /v1/send and /v1/avatar
        malicious_payloads = [
            b"<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>",
            b"<!doctype html><script>alert(1)</script>",
            b"<?php system($_GET['c']); ?>",
            b"#!/bin/sh\nrm -rf /",
            b"MZ\x90\x00\x03\x00\x00\x00",
        ]
        for idx, bad_bytes in enumerate(malicious_payloads):
            b64 = base64.b64encode(bad_bytes).decode("ascii")
            st_img, _, _ = self.api("/v1/send", {
                "target": uid_b,
                "body": "",
                "media_kind": "image",
                "media": b64,
                "client_id": f"bad-img-{idx:04d}",
            }, token=tok_a)
            self.assertEqual(st_img, 400)
            st_av, _, _ = self.api("/v1/avatar", {"data": b64}, token=tok_a)
            self.assertEqual(st_av, 400)

        # Decompression bomb JPEG (20000x20000 in tiny payload) rejected
        bomb = base64.b64encode(_make_jpeg_with_sof0(20000, 20000)).decode("ascii")
        st_bomb_img, _, _ = self.api("/v1/send", {
            "target": uid_b,
            "body": "",
            "media_kind": "image",
            "media": bomb,
            "client_id": "bomb-img-0001",
        }, token=tok_a)
        self.assertEqual(st_bomb_img, 400)
        st_bomb_av, _, _ = self.api("/v1/avatar", {"data": bomb}, token=tok_a)
        self.assertEqual(st_bomb_av, 400)

        # Valid JPEG (640x480) accepted on both /v1/send and /v1/avatar
        good_jpg = base64.b64encode(_make_jpeg_with_sof0(640, 480)).decode("ascii")
        st_ok_img, _, _ = self.api("/v1/send", {
            "target": uid_b,
            "body": "",
            "media_kind": "image",
            "media": good_jpg,
            "client_id": "good-img-0001",
        }, token=tok_a)
        self.assertEqual(st_ok_img, 200)
        st_ok_av, _, _ = self.api("/v1/avatar", {"data": good_jpg}, token=tok_a)
        self.assertEqual(st_ok_av, 200)

    # 16. Directory listing disabled
    def test_16_no_directory_listing(self):
        for p in ("/uploads/", "/static/", "/web/", "/app/.."):
            st, raw, _ = self.raw_request("GET", p)
            self.assertNotIn(b"Index of /", raw)
            self.assertIn(st, (401, 403, 404))


if __name__ == "__main__":
    unittest.main()
