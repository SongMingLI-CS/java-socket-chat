"""Real browser, bounded history cache, preserved draft, and re-entry on a fresh tab."""

import hashlib
import json
import re
import traceback

from buildchat import w
from demo import populate
from extended import hooked, idle, ids, latest, until
from flow import login, room, send
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def exercise(browser, app, d, report):
    errors = []
    secret = populate(d)
    page = hooked(browser, errors)
    page.goto(app.base)
    login(page, "azuki", secret)
    expect(page.locator("#list .row")).to_have_count(10)
    keys = page.locator("#list .row").evaluate_all("els=>els.map(e=>e.dataset.key)")
    target = "p:haru"
    assert len(set(keys)) == 10 and target in keys
    room(page, target)
    idle(page)
    first = ids(page)
    assert len(first) == 7
    page.fill("#editor", "今天带相机 📷")
    second = hooked(browser, errors)
    second.goto(app.base)
    login(second, "haru", secret)
    room(second, "p:azuki")
    idle(second)
    seen = []
    for k in keys:
        if k == target:
            continue
        page.evaluate("probe.reset()")
        room(page, k)
        until(page, "probe.stats.CHAT_HISTORY_RESP>=2")
        assert len(ids(page)) > 0
        assert not page.input_value("#editor")
        seen.append(k)
    idle(page)
    assert len(seen) == 9
    report["distinct_rooms"] = len(seen) + 1
    draft = page.locator('[data-key="p:haru"]')
    expect(draft).to_contain_text("[草稿]")
    send(second, "又有一次新的约会")
    expect(draft.locator(".rowSub i")).to_have_text("1")
    expect(draft).to_contain_text("今天带相机")
    page.evaluate("probe.reset()")
    room(page, target)
    expect(page.locator("#editor")).to_have_value("今天带相机 📷")
    latest(page, "又有一次新的约会")
    idle(page)
    assert page.evaluate("probe.sent.CHAT_HISTORY_REQ") == 2
    recovered = ids(page)
    assert len(recovered) == 8 and recovered[:7] == first
    report["evicted_reopen_queries"] = 2
    # A hot room needs one forward query, while an evicted one reloads the tail first.
    page.evaluate("probe.reset()")
    room(page, seen[-1])
    idle(page)
    assert page.evaluate("probe.sent.CHAT_HISTORY_REQ") == 1
    report["recent_reopen_queries"] = 1
    room(page, target)
    expect(page.locator("#editor")).to_have_value("今天带相机 📷")
    assert page.evaluate("""!Object.values(sessionStorage).concat(Object.values(localStorage))
           .some(x=>x.includes("今天带相机") || x.includes("又有一次新的约会"))""")
    page.reload()
    expect(page.locator("#list .row")).to_have_count(10)
    room(page, target)
    idle(page)
    assert ids(page) == recovered and not page.input_value("#editor")
    assert d.sql("SELECT COUNT(*) FROM message_request", "chat_demo_test") == "1"
    if errors:
        # Classify failures without publishing any raw browser messages or credentials.
        report["error_categories"] = [
            next(
                (
                    kind
                    for kind in (
                        "WebSocket",
                        "TypeError",
                        "ReferenceError",
                        "AbortError",
                        "SyntaxError",
                        "ResizeObserver",
                        "Failed to load resource",
                        "NetworkError",
                        "InvalidStateError",
                        "Unhandled",
                        "ERR_",
                        "DOMException",
                    )
                    if kind in msg
                ),
                "script" if msg.startswith("JS ") else "console",
            )
            for msg in errors
        ]
        report["error_codes"] = [
            m.group(0) for msg in errors if (m := re.search(r"ERR_[A-Z_]{1,40}", msg))
        ]
    assert not errors
    report.update(
        initial_rows=len(first),
        reloaded_rows=len(recovered),
        draft_survived_eviction=True,
        no_text_in_web_storage=True,
        draft_cleared_on_reload=True,
        page_errors=0,
    )


def main():
    report = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "passed": False,
    }
    try:
        with db() as d, Server(d) as app, sync_playwright() as pw:
            browser = pw.chromium.launch(
                channel="chrome",
                headless=True,
                args=["--disable-background-networking", "--no-first-run"],
            )
            try:
                report["chrome"] = browser.version
                exercise(browser, app, d, report)
            finally:
                browser.close()
        assert not d.directory.exists()
        report.update(passed=True, temporary_database_removed=True)
        print(
            "PASS ten conversations, eight recent windows, exact re-entry and transient draft",
            flush=True,
        )
    except Exception as exc:  # noqa: BLE001 - report only line numbers and type
        print(
            "FAIL",
            type(exc).__name__,
            [
                f.lineno
                for f in traceback.extract_tb(exc.__traceback__)
                if f.filename.endswith("cache_flow.py")
            ],
            flush=True,
        )
        raise SystemExit(1)
    finally:
        (w / "cache-results.json").write_text(
            json.dumps(report, indent=2), encoding="utf8"
        )


if __name__ == "__main__":
    main()
