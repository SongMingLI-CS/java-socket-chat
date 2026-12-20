"""Check packaged startup and least-privilege serving using only a new loopback test database."""

import json
import secrets
import sys
import traceback
from zipfile import ZipFile

import flow
from buildchat import w
from flow import ready, room, send, session, signup
from isolated import db
from migration_flow import check, command, record
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def missing_file(d, filename, stage):
    # Only temporary copies of the executable are changed.
    path = w / ("missing-" + stage + ".jar")
    try:
        with ZipFile(jar, "r") as original, ZipFile(path, "w") as reduced:
            assert filename in original.namelist()
            for item in original.infolist():
                if item.filename != filename:
                    reduced.writestr(item, original.read(item))
        check(
            "removed " + filename + " blocks readiness",
            command(Server(d, appjar=path), [], False, "stage=" + stage),
        )
    finally:
        path.unlink(missing_ok=True)


def run():
    with db() as d:
        s = Server(d)
        check("initialize before any serving process", command(s, ["--init-db"], True))
        missing_file(
            d, "com/chat/server/handler/MessageStatusHandler.class", "handlers"
        )
        missing_file(d, "web/js/model.js", "listeners")
        missing_file(d, "db/migration/V16__membership_window.sql", "schema")
        missing_file(d, "db/migration/V18__messages_archive_inbox.sql", "schema")
        # The minimal running account must not need global DDL or grant privileges.
        user = "lab_app"
        password = secrets.token_hex(20)
        d.sql(f"""CREATE USER '{user}'@'localhost' IDENTIFIED BY '{password}';
        GRANT SELECT,INSERT,UPDATE,DELETE ON chat_demo_test.* TO '{user}'@'localhost';""")
        app = {
            "CHAT_DB_USER": user,
            "CHAT_DB_PASSWORD": password,
            "CHAT_DB_VERIFYONLY": "true",
            "CHAT_SERVER_SOCKET_ENABLED": "false",
        }
        s = Server(d, more=app)
        check("no DDL needed for explicit verify", command(s, ["--verify-db"], True))
        with s, sync_playwright() as pw:
            flow.url = s.base
            browser = pw.chromium.launch(
                channel="chrome",
                headless=True,
                args=["--no-first-run", "--disable-background-networking"],
            )
            try:
                errors = []
                p = session(browser, errors)
                q = session(browser, errors)
                signup(p, "case1", "春分", secrets.token_hex(16))
                signup(q, "case2", "小满", secrets.token_hex(16))
                # Two temporary non-friend accounts. Use the same authorized application path as the UI.
                assert p.evaluate("""async()=>{
                    const {Wire} = await import('/js/model.js');
                    return typeof Wire.prototype.request==='function';
                }""")
                p.locator("#plus").click()
                p.locator("#floating").get_by_text("添加好友").click()
                p.fill("#modal input[type=search]", "case2")
                flow.button(p, "搜索")
                result = p.locator("#modal .person").filter(has_text="case2")
                expect(result).to_be_visible()
                p.keyboard.press("Escape")
                flow.add(p, "case2", "一起读书")
                flow.accept(q, "一起读书")
                p.locator("#contacts").click()
                room(p, "p:case2")
                room(q, "p:case1")
                send(p, "本机读写账号完成测试")
                expect(q.locator(".bubble").last).to_have_text("本机读写账号完成测试")
                p.reload()
                ready(p)
                room(p, "p:case2")
                expect(p.locator(".bubble")).to_have_count(1)
                check(
                    "read-write account can register, approve, send and resume with verifyOnly",
                    not errors,
                )
                stage_log = s.log.read_text(encoding="utf-8", errors="ignore")
                check(
                    "web only with safe startup logs",
                    "tcp=off" in stage_log
                    and password not in stage_log
                    and d.pw not in stage_log
                    and "jdbc:mysql:" not in stage_log,
                )
                check(
                    "application assets packaged correctly",
                    all(
                        s.get(asset)
                        for asset in (
                            "",
                            "js/app.js",
                            "js/panels.js",
                            "js/model.js",
                            "js/view.js",
                            "css/style.css",
                            "assets/mark.svg",
                            "assets/sky.svg",
                            "runtime.js",
                        )
                    ),
                )
            finally:
                browser.close()
        check("graceful stop of web-only process", s.p.returncode == 0)
        check(
            "minimal account can audit its own committed rows",
            command(s, ["--verify-db"], True),
        )
        # Same application rows, same app identity, DB server still isolated.
        d.sql(
            "CREATE DATABASE blank_test CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
        )
        d.sql(
            f"GRANT SELECT,INSERT,UPDATE,DELETE ON blank_test.* TO '{user}'@'localhost'"
        )
        bad = Server(d, more={**d.config("blank_test"), **app})
        check(
            "no DDL fallback in an empty app database",
            command(bad, [], False, "stage=schema")
            and not d.sql("show tables", "blank_test"),
        )
    (w / "readiness-results.json").write_text(
        json.dumps(record, indent=2), encoding="utf8"
    )


if __name__ == "__main__":
    try:
        run()
    except Exception as error:
        print(
            "FAIL",
            type(error).__name__,
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(error.__traceback__)
                if x.filename.endswith(
                    (
                        "readiness.py",
                        "flow.py",
                        "migration_flow.py",
                        "run_local.py",
                        "isolated.py",
                    )
                )
            ],
        )
        sys.exit(1)
