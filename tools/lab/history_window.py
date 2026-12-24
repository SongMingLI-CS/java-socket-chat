"""Bounded browser history and read positions against 100,000 synthetic rows."""

import hashlib
import json
import secrets
import time
import traceback

import flow
from buildchat import w
from capacity import seed
from extended import hooked, ids, latest, sql_wait, until
from flow import button, capture, click, login, room, send, wait
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def run():
    errors = []
    result = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "windows": [],
    }
    with db() as d, Server(d) as server, sync_playwright() as pw:

        def sql(query):
            return d.sql(query, "chat_demo_test")

        password = secrets.token_hex(16)
        seed(sql, password)
        sql("DELETE FROM group_read WHERE qq_id='load000'")
        read = (
            "SELECT COALESCE(MAX(last_msg_id),0) FROM group_read WHERE qq_id='load000'"
        )
        b = pw.chromium.launch(
            channel="chrome",
            headless=True,
            args=["--disable-background-networking", "--no-first-run"],
        )
        flow.url = server.base
        p, q = hooked(b, errors), hooked(b, errors)
        result["chrome"] = b.version

        def window(first, last):
            expect(p.locator("#messages .message[data-id]").first).to_have_attribute(
                "data-id", str(first)
            )
            expect(p.locator("#messages .message[data-id]").last).to_have_attribute(
                "data-id", str(last)
            )
            got = ids(p)
            assert len(got) <= 240 and got == list(range(first, last + 1))
            result["windows"].append(
                {
                    "first": first,
                    "last": last,
                    "bubble_count": len(got),
                    "group_read": int(sql(read)),
                }
            )

        try:
            for actor, account in [(q, "load001"), (p, "load000")]:
                actor.set_default_timeout(12000)
                actor.goto(flow.url)
                login(actor, account, password)
            room(q, "g:1")
            latest(q, "历史样本 100000 🐾")
            start = time.monotonic()
            room(p, "g:1")
            wait(p, "#later")
            window(90002, 90161)
            result["open_ms"] = round(1000 * (time.monotonic() - start), 2)
            result["opening_queries"] = p.evaluate("probe.sent.CHAT_HISTORY_REQ")
            assert result["opening_queries"] == 5
            expect(p.locator(".unreadLine")).to_be_in_viewport()
            capture(p, "long-gap")
            send(q, "上翻时收到的新消息")
            until(p, "probe.stats.GROUP_CHAT===1", timeout_ms=12000)
            p.wait_for_timeout(720)
            window(90002, 90161)
            assert sql(read) == "0"
            click(p, "#later")
            window(90082, 90321)
            assert sql(read) == "0"
            click(p, "#earlier")
            window(90042, 90281)
            assert sql(read) == "0"
            click(p, "#jump")
            expect(p.locator("#modal")).to_contain_text("标为已读")
            p.keyboard.press("Escape")
            p.wait_for_timeout(300)
            assert sql(read) == "0"
            click(p, "#jump")
            button(p, "跳到最新并标为已读")
            latest(p, "上翻时收到的新消息")
            sql_wait(p, sql, read, 100001)
            window(99962, 100001)
            expect(p.locator("#later")).to_be_hidden()
            for n in range(1, 7):
                click(p, "#earlier")
                window(99962 - 40 * n, min(100001, 99962 - 40 * n + 239))
            wait(p, "#later")
            click(p, "#later")
            window(99762, 100001)
            assert sql(read) == "100001" and not errors
            result.update(
                initial_rows=100000,
                initial_group_rows=10000,
                live_pushes=1,
                explicit_jump=True,
                read_before_jump=0,
                final_read=100001,
                errors=len(errors),
            )
            (w / "history-window-results.json").write_text(
                json.dumps(result, indent=2), encoding="utf8"
            )
            print(
                "PASS 10000 group entries, one live message, bounded pages, read position checked",
                flush=True,
            )
        except Exception as error:  # noqa: BLE001 - scrub diagnostics before reporting
            if p.locator("#app").is_visible():
                capture(p, "failed-window")
            print(
                "FAIL",
                type(error).__name__,
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(error.__traceback__)
                    if x.filename.endswith(
                        ("history_window.py", "flow.py", "extended.py")
                    )
                ],
                result["windows"][-1:],
                ids(p)[:1],
                ids(p)[-1:],
                len(errors),
            )
            raise SystemExit(1)
        finally:
            b.close()


if __name__ == "__main__":
    run()
