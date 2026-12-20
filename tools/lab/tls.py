"""Only disposable test endpoints are used."""

import asyncio
import base64
import concurrent.futures
import datetime as dt
import hashlib
import ipaddress
import json
import re
import secrets
import ssl
import subprocess as sp
import sys
import traceback
from pathlib import Path

import aiohttp
import flow
from buildchat import env, w
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from isolated import db, port
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def certify(proxy, proof):
    packet = proxy.stdout.readline()
    assert packet.startswith(b"PUBLIC ")
    public = base64.b64decode(packet[7:].strip(), validate=True)
    pin = base64.b64encode(hashlib.sha256(public).digest()).decode("ascii")
    issuer = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "127.0.0.1")])
    signer = x509.Name(
        [x509.NameAttribute(x509.NameOID.COMMON_NAME, "Disposable loopback lab")]
    )
    now = dt.datetime.now(dt.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(signer)
        .public_key(serialization.load_der_public_key(public))
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=2))
        .not_valid_after(now + dt.timedelta(minutes=15))
        .add_extension(
            x509.SubjectAlternativeName(
                [x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]
            ),
            False,
        )
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), True)
        .add_extension(
            x509.ExtendedKeyUsage([x509.ExtendedKeyUsageOID.SERVER_AUTH]), False
        )
        .sign(issuer, hashes.SHA256())
    )
    ca = (
        x509.CertificateBuilder()
        .subject_name(signer)
        .issuer_name(signer)
        .public_key(issuer.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=2))
        .not_valid_after(now + dt.timedelta(minutes=15))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), True)
        .add_extension(
            x509.KeyUsage(False, False, False, False, False, True, True, False, False),
            True,
        )
        .add_extension(
            x509.SubjectKeyIdentifier.from_public_key(issuer.public_key()), False
        )
        .sign(issuer, hashes.SHA256())
    )
    response = base64.b64encode(cert.public_bytes(serialization.Encoding.PEM)).decode(
        "ascii"
    )
    proxy.stdin.write(
        json.dumps({"response": response, "proof": proof}).encode("ascii") + b"\n"
    )
    proxy.stdin.flush()
    assert proxy.stdout.readline().strip() == b"LAB READY"
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(
        cadata=ca.public_bytes(serialization.Encoding.PEM).decode("ascii")
    )
    return pin, context


async def check_proxy(s, root, context, proof, info):
    assert context.verify_mode == ssl.CERT_REQUIRED and context.check_hostname
    ws = root.replace("https://", "wss://") + "/ws"
    backend = f"ws://127.0.0.1:{s.ws}/ws"
    async with aiohttp.ClientSession(
        trust_env=False, timeout=aiohttp.ClientTimeout(total=6)
    ) as pool:
        async with pool.get(root, ssl=context) as response:
            assert response.status == 200 and b"<html" in await response.read()
            info["strict_ca_and_hostname_https"] = True
        # The test proxy accepts only its real loopback peer. Supplied address fields are discarded.
        forged = {
            "X-Forwarded-For": "192.0.2.5",
            "X-Chat-Client": "192.0.2.5",
            "X-Chat-Proxy": "ignored",
        }
        async with pool.ws_connect(
            ws, origin=root, ssl=context, headers=forged
        ) as client:
            await client.send_json(
                {"type": "HEARTBEAT", "clientMsgId": "probe", "content": "{}"}
            )
            frame = await client.receive_json(timeout=4)
            assert frame["type"] == "HEARTBEAT_RESP"
            info["strict_ca_and_hostname_wss"] = True
        for untrusted in (
            {},
            {"X-Chat-Client": "192.0.2.5"},
            {"X-Chat-Proxy": proof},
            {"X-Chat-Proxy": proof, "X-Chat-Client": "192.0.2.2,192.0.2.5"},
        ):
            async with pool.ws_connect(backend, origin=root, headers=untrusted) as c:
                frame = await c.receive(timeout=4)
                assert frame.type == aiohttp.WSMsgType.CLOSE and frame.data == 1008
        info["rejected_untrusted_connections"] = 4

        # Register disposable test principals via the real proxy. The two UI registrations
        # already consumed two of three slots. A supplied header must not change budgets.
        async def signup(address, suffix):
            opts = (
                {"headers": {"X-Chat-Client": address, "X-Chat-Proxy": proof}}
                if address
                else {"headers": forged, "ssl": context}
            )
            async with pool.ws_connect(
                backend if address else ws, origin=root, **opts
            ) as c:
                await c.send_json(
                    {
                        "type": "REGISTER_REQ",
                        "clientMsgId": "fixture-" + suffix,
                        "content": json.dumps(
                            {
                                "qqId": "lab_" + suffix,
                                "nickname": "天气",
                                "password": secrets.token_hex(13),
                            }
                        ),
                    }
                )
                reply = await c.receive_json(timeout=5)
                return json.loads(reply["content"])

        assert (await signup(None, "third"))["success"]
        assert (await signup(None, "over"))["code"] == "RATE_LIMITED"
        # Simulate the authenticated proxy's next upstream client, never use an external address.
        assert (await signup("192.0.2.5", "other"))["success"]
        info["separate_registration_budget"] = True
        info["untrusted_forwarding_fields_discarded"] = True


def main():
    proof = secrets.token_urlsafe(36)
    serverport = port()
    root = "https://127.0.0.1:" + str(serverport)
    info = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "scope": "loopback only, ephemeral in-memory test certificate; browser allows only the matching SPKI exception, no system trust changes",
        "direct_http_origin_blocked": False,
    }
    with (
        db() as d,
        Server(
            d,
            more={
                "CHAT_SERVER_SOCKET_ENABLED": "false",
                "CHAT_SECURITY_ALLOWEDORIGINS": root,
                "CHAT_SECURITY_TRUSTEDPROXY": "true",
                "CHAT_SECURITY_PROXYSECRET": proof,
                "CHAT_SECURITY_SOURCEPERMINUTE": "3",
            },
        ) as s,
    ):
        proxy = sp.Popen(
            [
                "node",
                str(Path(__file__).with_name("loopback.mjs")),
                str(serverport),
                str(s.http),
                str(s.ws),
            ],
            stdout=sp.PIPE,
            stderr=sp.PIPE,
            stdin=sp.PIPE,
            env=env,
            creationflags=sp.CREATE_NO_WINDOW,
        )
        try:
            with concurrent.futures.ThreadPoolExecutor(1) as pool:
                task = pool.submit(certify, proxy, proof)
                try:
                    pin, context = task.result(timeout=15)
                except Exception:
                    proxy.terminate()
                    raise
            with sync_playwright() as pw:
                b = pw.chromium.launch(
                    headless=True,
                    channel="chrome",
                    args=[
                        "--disable-background-networking",
                        "--no-first-run",
                        "--ignore-certificate-errors-spki-list=" + pin,
                    ],
                )
                try:
                    info["browser"] = b.version
                    flow.url = root + "/"
                    errors = []
                    sockets = []
                    p, q = flow.session(b, errors), flow.session(b, errors)
                    for item in (p, q):
                        item.on("websocket", lambda ws: sockets.append(ws.url))
                        item.set_default_timeout(10000)
                    resp = p.goto(flow.url)
                    assert resp.status == 200 and p.evaluate("isSecureContext")
                    info["response_headers_checked"] = [
                        "cache-control",
                        "x-content-type-options",
                        "content-security-policy",
                        "referrer-policy",
                    ]
                    assert (
                        resp.headers["cache-control"] == "no-store"
                        and resp.headers["x-content-type-options"] == "nosniff"
                        and "frame-ancestors 'none'"
                        in resp.headers["content-security-policy"]
                        and resp.headers["referrer-policy"] == "no-referrer"
                    )
                    flow.signup(p, "tls_a", "晴天", secrets.token_hex(13))
                    flow.signup(q, "tls_b", "雨点", secrets.token_hex(13))
                    flow.add(p, "tls_b", "代理回环验收")
                    flow.accept(q, "代理回环验收")
                    flow.click(p, "#contacts")
                    flow.room(p, "p:tls_b")
                    flow.room(q, "p:tls_a")
                    for actor, peer, body in (
                        (p, q, "第一条 🌤"),
                        (q, p, "收到消息 ☔"),
                    ):
                        flow.send(actor, body)
                        expect(
                            peer.locator(".message:not(.mine) .bubble").last
                        ).to_have_text(body)
                    p.reload()
                    flow.ready(p)
                    flow.room(p, "p:tls_b")
                    expect(p.locator(".message[data-id] .bubble")).to_have_count(2)
                    assert len(sockets) >= 3 and all(
                        v == "wss://127.0.0.1:" + str(serverport) + "/ws"
                        for v in sockets
                    )
                    assert not errors
                    info.update(
                        websocket_count=len(sockets),
                        all_same_origin_wss_ws_path=True,
                        two_way_messages=2,
                        reloaded_history_rows=2,
                        page_errors=len(errors),
                    )
                    # The built-in local site is outside this temporary TLS-only origin list.
                    blocked = b.new_page()
                    blocked.goto(s.base)
                    code = blocked.evaluate("""async()=>await new Promise((ok,fail)=>{
                      const sock=new WebSocket("ws://127.0.0.1:"+globalThis.CHAT_WS_PORT);
                      const timer=setTimeout(()=>{sock.close();fail(new Error("deadline"))},4000);
                      sock.onclose=e=>{clearTimeout(timer);ok(e.code)};
                    })""")
                    assert code == 1008
                    info.update(
                        direct_http_origin_blocked=True, blocked_close_code=code
                    )
                    assert (
                        d.sql("SELECT COUNT(*) FROM message_request", "chat_demo_test")
                        == "2"
                    )
                finally:
                    b.close()
            asyncio.run(check_proxy(s, root, context, proof, info))
            assert proof.encode() not in s.log.read_bytes()
            info["proxy_credential_not_in_server_log"] = True
        finally:
            if proxy.poll() is None:
                try:
                    proxy.stdin.write(b"\n")
                    proxy.stdin.flush()
                except BrokenPipeError:
                    pass
            try:
                o, e = proxy.communicate(timeout=12)
            except sp.TimeoutExpired:
                proxy.terminate()
                o, e = proxy.communicate(timeout=10)
                raise
            if proxy.returncode:
                print(
                    "Node helper error codes",
                    re.findall(r"ERR_[A-Z0-9_]+", e.decode("utf8", "ignore"))[:5],
                )
        counts = re.search(rb"COUNTS (\d+) (\d+) (\d+) (\d+)", o)
        assert counts and proxy.returncode == 0
        info.update(
            dict(
                zip(
                    [
                        "static_first_requests",
                        "ws_upgrades",
                        "tls_12_connections",
                        "tls_13_connections",
                    ],
                    map(int, counts.groups()),
                )
            )
        )
        assert info["ws_upgrades"] >= 3 and (
            info["tls_12_connections"] + info["tls_13_connections"] >= 3
        )
    assert s.p.returncode == 0 and not d.directory.exists()
    info.update(
        application_exit=s.p.returncode,
        db_directory_cleaned=True,
        proxy_exit=proxy.returncode,
    )
    (w / "tls-results.json").write_text(
        json.dumps(info, indent=2) + "\n", encoding="utf8"
    )
    print(json.dumps(info))


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # noqa: BLE001 - sanitize at the lab boundary
        print(
            type(e).__name__,
            [
                (Path(a.filename).name, a.lineno)
                for a in traceback.extract_tb(e.__traceback__)
                if a.filename.endswith(("flow.py", "tls.py"))
            ],
            re.findall(r"ERR_[A-Z_]+", str(e)),
        )
        sys.exit(1)
