"""Slow summary replies under sustained pushes and a delayed read confirmation."""

import hashlib
import json
import secrets
import time
import traceback

import flow
from buildchat import w
from extended import held, hold, hooked, idle, ids, latest, release, sql_wait, until
from flow import accept, add, click, room, send, signup
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def main():
    report = {
        "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "passed": False,
    }
    errors = []
    with db() as d, Server(d) as server, sync_playwright() as pw:
        flow.url = server.base

        def sql(q):
            return d.sql(q, "chat_demo_test")

        browser = pw.chromium.launch(
            channel="chrome",
            headless=True,
            args=["--no-first-run", "--disable-background-networking"],
        )
        try:
            report["browser"] = browser.version
            p, q = (hooked(browser, errors) for _ in range(2))
            key = secrets.token_hex(15)
            signup(p, "piper", "林知夏", key)
            signup(q, "river", "周予安", key)
            add(p, "river", "一起散步")
            accept(q, "一起散步")
            click(p, "#contacts")
            room(p, "p:river")
            click(q, "#chats")
            idle(q)
            row = q.locator('#list .row[data-key="p:piper"]')
            badge = row.locator(".rowSub i")
            expect(row).to_have_count(0)
            q.evaluate("probe.reset()")
            samples = report["snapshots"] = []
            # A delivery occurs during every summary request. The pending reply is
            # an authoritative lower bound and must make progress before the next one.
            hold(q, "CONVERSATION_LIST_RESP")
            start = time.perf_counter()
            send(p, "步行记录 1")
            for seq in range(1, 9):
                held(q)
                send(p, "步行记录 " + str(seq + 1))
                until(q, "probe.stats.PRIVATE_CHAT===" + str(seq + 1))
                hold(q, "CONVERSATION_LIST_RESP")
                release(q)
                held(q)
                samples.append(
                    {
                        "received": seq + 1,
                        "displayed": int(badge.inner_text()) if badge.count() else 0,
                        "elapsed_ms": round((time.perf_counter() - start) * 1000, 2),
                    }
                )
                assert samples[-1]["displayed"] == seq, (
                    "preview stalled while live frames arrived"
                )
                expect(row).to_contain_text("步行记录 " + str(seq))
            release(q)
            expect(badge).to_have_text("9")
            expect(row).to_contain_text("步行记录 9")
            report["summary_requests"] = q.evaluate("probe.sent.CONVERSATION_LIST_REQ")
            assert report["summary_requests"] == 9
            assert not q.evaluate("probe.sent.MSG_READ_REQ")
            print(
                "PASS active preview moves during eight delayed summaries", flush=True
            )

            hold(q, "MSG_READ_RESP")
            room(q, "p:piper")
            held(q)
            send(p, "第十条")
            latest(q, "第十条")
            unread = "SELECT COUNT(*) FROM messages WHERE to_id='river' AND is_read=0"
            assert sql(unread) == "1"
            release(q)
            sql_wait(q, sql, unread, 0)
            expect(badge).to_have_count(0)
            expect(row).to_contain_text("第十条")
            idle(q)
            assert ids(q) == list(
                map(
                    int, sql("SELECT msg_id FROM messages ORDER BY msg_id").splitlines()
                )
            )
            assert len(ids(q)) == 10 and not errors
            report.update(
                first_pair_rows=10,
                page_errors=0,
                unread_after_ten=0,
                delayed_read_response=True,
            )
            print(
                "PASS exact transcript and advancing read position after late read reply",
                flush=True,
            )

            # Each delayed summary now overlaps a read of the open conversation.
            # Advancing that cursor must not starve unrelated contacts.
            z = hooked(browser, errors)
            signup(z, "hazel", "程屿", key)
            add(z, "river", "约骑")
            accept(q, "约骑")
            click(z, "#contacts")
            room(z, "p:river")
            click(q, "#chats")
            room(q, "p:piper")
            idle(q)
            other = q.locator('#list .row[data-key="p:hazel"]')
            extra = report["concurrent_reads"] = []
            q.evaluate("probe.reset()")
            hold(q, "CONVERSATION_LIST_RESP")
            send(z, "约骑 1")
            for seq in range(1, 5):
                held(q)
                send(p, "新位置 " + str(seq))
                latest(q, "新位置 " + str(seq))
                until(q, "probe.stats.MSG_READ_RESP===" + str(seq))
                send(z, "约骑 " + str(seq + 1))
                until(q, "probe.stats.PRIVATE_CHAT===" + str(2 * seq + 1))
                hold(q, "CONVERSATION_LIST_RESP")
                release(q)
                held(q)
                n = other.locator(".rowSub i")
                extra.append(
                    {
                        "read_responses": seq,
                        "other_unread_displayed": int(n.inner_text())
                        if n.count()
                        else 0,
                        "active_badges": badge.count(),
                    }
                )
                assert extra[-1]["other_unread_displayed"] == seq, (
                    "reading stalled another contact"
                )
                assert not extra[-1]["active_badges"], "old reply restored a read badge"
                expect(other).to_contain_text("约骑 " + str(seq))
            release(q)
            expect(other.locator(".rowSub i")).to_have_text("5")
            expect(row).to_contain_text("新位置 4")
            assert sql(unread) == "5"
            assert len(ids(q)) == 14 and not errors
            report.update(
                rows_before_switch=int(sql("SELECT COUNT(*) FROM messages")),
                other_unread_before_switch=int(sql(unread)),
                active_rows=len(ids(q)),
            )
            assert report["rows_before_switch"] == 19
            print("PASS delayed summaries while reading a different room", flush=True)
            # A list snapshot captured *before* the room is opened contains an
            # obsolete badge. It must not come back after the read is confirmed.
            idle(q)
            q.evaluate("probe.reset()")
            hold(q, "CONVERSATION_LIST_RESP")
            send(z, "约骑 6")
            held(q)
            room(q, "p:hazel")
            latest(q, "约骑 6")
            until(q, "probe.stats.MSG_READ_RESP===1")
            sql_wait(q, sql, unread, 0)
            hold(q, "CONVERSATION_LIST_RESP")
            release(q)
            held(q)
            expect(other.locator(".rowSub i")).to_have_count(0)
            expect(other).to_contain_text("约骑 6")
            release(q)
            idle(q)
            assert len(ids(q)) == 6 and not errors
            assert sql("SELECT COUNT(*) FROM messages") == "20"
            report.update(
                final_rows=20,
                after_switch_unread=0,
                stale_badge_suppressed=True,
                passed=True,
            )
            print(
                "PASS stale badge stays cleared when opening the other room", flush=True
            )
        except Exception as exc:  # noqa: BLE001 - report no content or frames
            print(
                "FAIL",
                type(exc).__name__,
                [
                    f.lineno
                    for f in traceback.extract_tb(exc.__traceback__)
                    if f.filename.endswith("stream.py")
                ],
                len(errors),
                flush=True,
            )
            raise SystemExit(1)
        finally:
            browser.close()
            (w / "stream-results.json").write_text(
                json.dumps(report, indent=2), encoding="utf8"
            )


if __name__ == "__main__":
    main()
