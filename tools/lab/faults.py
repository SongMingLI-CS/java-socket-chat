"""Failure drills, using only disposable schemas created by this runner."""

import hashlib
import json
import re
import socket
import sys
import time
import traceback
from secrets import token_hex

import flow
from buildchat import w
from extended import (
    held,
    hold,
    hooked,
    latest,
    passed,
    release,
    report,
    signout,
)
from flow import add, button, click, login, ready, room, send, signup, wait
from isolated import db
from lifecycle import metrics
from playwright.sync_api import expect, sync_playwright
from run_local import Server


def start(browser, d, s, errors):
    flow.url = s.base

    def sql(stmt):
        return d.sql(stmt, "chat_demo_test")

    p, q = hooked(browser, errors), hooked(browser, errors)
    pw = token_hex(14)
    # The synthetic legacy digest never leaves this test.
    sql(
        "INSERT INTO users(qq_id,nickname,password) VALUES('panda','小熊','"
        + hashlib.sha256(pw.encode("utf-8")).hexdigest()
        + "')"
    )
    sql(
        "CREATE TRIGGER fail_issue BEFORE INSERT ON login_sessions FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='temporary fixture'"
    )
    p.goto(flow.url)
    login(p, "panda", pw)
    expect(p.locator("#toast")).to_contain_text("无法保留")
    passed(
        "temporary login survives unavailable session store",
        p.evaluate('!localStorage.getItem("qingyu.resume")')
        and sql("SELECT COUNT(*) FROM login_sessions") == "0",
    )
    passed(
        "successful legacy login conditionally upgrades digest",
        sql(
            "SELECT COUNT(*) FROM users WHERE qq_id='panda' AND password LIKE 'pbkdf2-sha256$%'"
        )
        == "1",
    )
    sql("DROP TRIGGER fail_issue")
    signout(p)
    expect(p.locator("#authNotice")).to_have_text("已退出登录")
    passed("zero revoked rows is a confirmed logout")
    login(p, "panda", pw)
    sql(
        "CREATE TRIGGER fail_revoke BEFORE DELETE ON login_sessions FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='temporary fixture'"
    )
    signout(p)
    expect(p.locator("#authNotice")).to_contain_text("未确认")
    passed(
        "revocation failure says unknown and clears browser login",
        p.evaluate('!localStorage.getItem("qingyu.resume")')
        and sql("SELECT COUNT(*) FROM login_sessions") == "1",
    )
    sql("DROP TRIGGER fail_revoke")
    login(p, "panda", pw)
    signup(q, "sheep", "羊咩咩", pw)
    add(p, "sheep", "今天有空吗")
    click(q, "#contacts")
    click(q, ".newContacts")
    # Multi-row friend insert must roll back even after the first half succeeded.
    sql("""CREATE TRIGGER fail_second BEFORE INSERT ON friends FOR EACH ROW
        SET NEW.friend_id=IF(NEW.user_id='panda',NULL,NEW.friend_id)""")
    button(q, "同意")
    wait(q, "#modal .dialogError")
    passed(
        "friend insert fault rolls back both rows and leaves decision pending",
        sql("SELECT COUNT(*) FROM friends") == "0"
        and sql("SELECT COUNT(*) FROM friend_requests WHERE status=0") == "1",
    )
    sql("DROP TRIGGER fail_second")
    button(q, "同意")
    expect(q.locator("#modal")).not_to_be_visible()
    passed(
        "retry friend approval makes two reciprocal rows and one decision",
        sql("SELECT COUNT(*) FROM friends") == "2"
        and sql("SELECT COUNT(*) FROM friend_requests WHERE status=1") == "1",
    )
    click(p, "#contacts")
    room(p, "p:sheep")
    room(q, "p:panda")
    send(q, "重启后也应该在")
    latest(p, "重启后也应该在")
    click(p, "#plus")
    p.locator("#floating").get_by_text("创建群聊").click()
    p.fill("#modal .field input", "一起野餐")
    p.locator(".memberCheck").filter(has_text="羊咩咩").click()
    sql(
        "CREATE TRIGGER fail_second_member BEFORE INSERT ON group_members FOR EACH ROW SET NEW.qq_id=IF(NEW.qq_id='sheep',NULL,NEW.qq_id)"
    )
    button(p, "创建")
    wait(p, "#modal .dialogError")
    passed(
        "membership fault leaves no half-created group or receipt",
        sql(
            "SELECT (SELECT COUNT(*) FROM chat_groups)+(SELECT COUNT(*) FROM group_members)+(SELECT COUNT(*) FROM group_creation)"
        )
        == "0",
    )
    sql("DROP TRIGGER fail_second_member")
    hold(p, "GROUP_CREATE_RESP")
    button(p, "创建")
    held(p)
    expect(p.locator("#modal .primary")).to_be_enabled(timeout=15000)
    button(p, "创建")
    expect(p.locator("#title strong")).to_have_text("一起野餐")
    release(p)
    passed(
        "lost creation response and manual replay use a single group",
        sql("SELECT COUNT(*) FROM chat_groups") == "1"
        and sql("SELECT COUNT(*) FROM group_members") == "2"
        and sql("SELECT COUNT(*) FROM group_creation") == "1",
    )
    # Stage a message-store write failure. The UI must not claim the text was accepted.
    sql(
        "CREATE TRIGGER fail_outcome BEFORE INSERT ON message_request FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='temporary fixture'"
    )
    p.fill("#editor", "等恢复再发")
    click(p, "#send")
    wait(p, ".resend")
    passed(
        "receipt write fault rolls back body too",
        sql("SELECT COUNT(*) FROM messages WHERE msg_type='GROUP_CHAT'") == "0",
    )
    sql("DROP TRIGGER fail_outcome")
    click(p, ".resend")
    latest(p, "等恢复再发")
    passed(
        "receipt lookup followed by retry commits once",
        sql("SELECT COUNT(*) FROM messages WHERE msg_type='GROUP_CHAT'") == "1",
    )
    # Restart only this runner's JVM. The database and browser storage are retained across the restart.
    p.goto("about:blank")
    q.goto("about:blank")
    s.crash()
    s.start()
    p.goto(flow.url)
    ready(p)
    click(p, "#chats")
    room(p, "p:sheep")
    latest(p, "重启后也应该在")
    passed(
        "fresh application process recovers session and history",
        sql("SELECT COUNT(*) FROM login_sessions WHERE qq_id='panda'") == "2",
    )
    signout(p)
    expect(p.locator("#authNotice")).to_have_text("已退出登录")
    passed(
        "confirmed logout clears all outstanding sessions after restart",
        sql("SELECT COUNT(*) FROM login_sessions WHERE qq_id='panda'") == "0",
    )
    assert not errors


def check_transport(s, browser):
    # Use exactly the configured slots on the test listener.
    with socket.create_connection(("127.0.0.1", s.tcp), timeout=3) as first:
        first.settimeout(3)
        time.sleep(0.12)
        with socket.create_connection(("127.0.0.1", s.tcp), timeout=3) as second:
            try:
                closed = second.recv(1) == b""
            except (ConnectionAbortedError, ConnectionResetError):
                closed = True
            passed(
                "one-slot raw listener rejects a second concurrent pre-handshake",
                closed,
            )
        t = time.monotonic()
        try:
            while first.recv(1024):
                pass
        except (ConnectionAbortedError, ConnectionResetError):
            pass
        passed("incomplete raw handshake is released", time.monotonic() - t < 3)
    start = time.monotonic()
    header = bytes.fromhex("aced0005")
    ok = False
    retries = 0
    deadline = start + 2
    # Winsock may report the server closing a just-connected stream as
    # WSAECONNABORTED or WSAECONNRESET. Count every failed attempt and
    # reconcile it with the server after shutdown. Timeouts still fail.
    while time.monotonic() < deadline and not ok:
        try:
            with socket.create_connection(("127.0.0.1", s.tcp), timeout=2) as third:
                third.sendall(header)
                data = b""
                while len(data) < 4:
                    part = third.recv(4 - len(data))
                    if not part:
                        break
                    data += part
                ok = data == header
        except (ConnectionAbortedError, ConnectionResetError):
            pass
        if not ok:
            retries += 1
            time.sleep(0.05)
    passed(
        "new native stream is accepted after release",
        ok and time.monotonic() <= deadline,
    )
    with socket.create_connection(("127.0.0.1", s.ws), timeout=4) as silent:
        try:
            closed = silent.recv(1) == b""
        except (ConnectionAbortedError, ConnectionResetError):
            closed = True
        passed("incomplete WebSocket handshake deadline", closed)
    p = browser.new_page()
    p.goto(s.base)
    status = p.evaluate(
        """async port=>{
      let opened=0;
      return await new Promise(resolve=>{
        const timer=setTimeout(()=>resolve(false),5100);
        const socket=new WebSocket('ws://127.0.0.1:'+port);
        socket.onopen=()=>opened++;
        socket.onclose=()=>{clearTimeout(timer);resolve(opened===1);};
      });
    }""",
        s.ws,
    )
    passed("opened but unauthenticated WebSocket expires", status)
    p.close()
    return retries


def main():
    errors = []
    with db() as d, sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:
            with Server(
                d,
                more={
                    "CHAT_SERVER_SOCKET_MAXCONNECTIONS": "1",
                    "CHAT_SERVER_HANDSHAKEMILLIS": "900",
                    "CHAT_SERVER_AUTHMILLIS": "1500",
                },
            ) as s:
                retries = check_transport(s, browser)
            stopped = metrics(
                s.log.read_text(encoding="utf-8", errors="replace"), "STOPPED"
            )
            passed(
                "all raw refusals match the single-slot server counter",
                s.p.returncode == 0
                and stopped["tcpRejected"] == 1 + retries
                and stopped["tcp"] == 0
                and stopped["handlers"] == 0,
            )
            report["transport"] = {
                "retries": retries,
                "tcpRejected": stopped["tcpRejected"],
                "tcp": stopped["tcp"],
                "handlers": stopped["handlers"],
            }
            with Server(d) as s:
                start(browser, d, s, errors)
        except BaseException as e:
            print(
                "FAIL",
                type(e).__name__,
                str(e)
                if re.fullmatch(r"isolated SQL error (?:[0-9]+|unknown)", str(e))
                else "",
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith(("flow.py", "faults.py"))
                ],
                len(errors),
                flush=True,
            )
            for i, ctx in enumerate(browser.contexts):
                for j, pg in enumerate(ctx.pages):
                    if not pg.is_closed() and pg.url.startswith(s.base):
                        print(
                            i,
                            j,
                            pg.locator(
                                "#authNotice,#toast,.dialogError,#network"
                            ).all_text_contents(),
                        )
            s.show()
            sys.exit(1)
        finally:
            browser.close()
    (w / "faults-results.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8"
    )


if __name__ == "__main__":
    main()
