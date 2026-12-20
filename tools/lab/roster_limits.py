"""Exercise a 50-person roster, final seat, authorization changes and the explicit legacy switch."""

import hashlib
import json
import secrets
import traceback

from buildchat import w
from extended import hooked, idle, latest
from flow import button, capture, click, login, room
from interop import Console
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar

FIX = "chat_demo_test"


def prepare(sql, password):
    digest = hashlib.sha256(password.encode("ascii")).hexdigest()
    people = [
        (f"team{i:02}", "社长林知夏" if not i else f"摄影社成员{i:02}")
        for i in range(52)
    ]
    sql(
        "INSERT INTO users(qq_id,nickname,avatar_url,password) VALUES "
        + ",".join(
            f"('{key}','{name}','preset:{i % 12}','{digest}')"
            for i, (key, name) in enumerate(people)
        )
    )
    sql(
        "INSERT INTO friends(user_id,friend_id) VALUES "
        + ",".join(f"('team00','{key}'),('{key}','team00')" for key, _ in people[1:])
    )
    sql(
        "INSERT INTO chat_groups(name,owner_id) VALUES ('城市摄影社','team00');"
        "INSERT INTO group_members(group_id,qq_id) VALUES "
        + ",".join(f"(1,'{key}')" for key, _ in people[:50])
        + "; INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read) VALUES "
        "('team02','1','周六去东门拍日落吗？','GROUP_CHAT',NOW(),0)"
    )


def test_controls(browser, server, sql, password, report):
    errors = []
    p = hooked(browser, errors)
    p.set_default_timeout(9000)
    p.goto(server.base)
    login(p, "team00", password)
    room(p, "g:1")
    latest(p, "周六去东门拍日落吗？")
    idle(p)
    click(p, "#people")
    rows = p.locator(".rosterList .person:visible")
    expect(rows).to_have_count(50)
    p.locator(".roster input").fill("TEAM47")
    expect(rows).to_have_count(1)
    expect(rows.first).to_contain_text("摄影社成员47")
    p.locator(".roster input").fill("没有的名字")
    expect(rows).to_have_count(0)
    expect(p.locator(".rosterList .blank")).to_be_visible()
    p.locator(".roster input").fill("")
    expect(rows).to_have_count(50)
    capture(p, "roster-fifty")
    report["search"] = True
    print("PASS Fifty members, case-insensitive filter, no match, clear", flush=True)

    def select_candidate(uid):
        button(p, "邀请好友")
        p.fill("#modal input", uid)
        button(p, "邀请")
        expect(p.locator("#modal")).to_contain_text("对方只能查看本次加入后的消息")

    select_candidate("team51")
    # The relationship ended while the owner was reading the confirmation.
    sql(
        "DELETE FROM friends WHERE (user_id='team00' AND friend_id='team51') "
        "OR (user_id='team51' AND friend_id='team00')"
    )
    button(p, "确认邀请")
    expect(p.locator("#toast")).to_contain_text("请先互加好友")
    expect(rows).to_have_count(50)
    assert sql("SELECT COUNT(*) FROM group_changes") == "0"
    assert sql("SELECT COUNT(*) FROM group_members") == "50"
    assert p.evaluate("!sessionStorage.getItem('qingyu.change.team00')")
    report["friendship_rechecked"] = True
    print(
        "PASS Friendship changes during confirmation leave no receipt or partial membership",
        flush=True,
    )

    select_candidate("team50")
    button(p, "确认邀请")
    expect(rows).to_have_count(51)
    expect(p.get_by_role("button", name="群已满")).to_be_disabled()
    p.set_viewport_size({"width": 360, "height": 640})
    p.locator(".roster input").fill("摄影社成员50")
    expect(rows).to_have_count(1)
    expect(rows.first.locator(".removePerson")).to_be_in_viewport()
    assert p.evaluate("document.documentElement.scrollWidth<=innerWidth")
    expect(p.locator("#drawer #toast")).to_contain_text("已邀请")
    assert p.evaluate("""() => {
        const rect=sel=>document.querySelector(sel).getBoundingClientRect();
        const notice=rect('#toast'), head=rect('#drawer .modalTop'), list=rect('#drawer .modalBody');
        return head.bottom<=list.top+1 && list.bottom<=notice.top+1 &&
            notice.bottom<=innerHeight && notice.left>=0 && notice.right<=innerWidth;
    }""")
    capture(p, "roster-full")
    button(p, "收起")
    expect(p.locator("body > #toast")).to_have_count(1)
    expect(p.locator("#drawer")).to_be_hidden()
    report["notice_outside_interactive_area"] = True
    assert sql("SELECT COUNT(*) FROM group_members") == "51"
    assert sql("SELECT COUNT(*) FROM group_changes") == "1"
    assert not errors
    report["filled_last_seat"] = True
    print(
        "PASS Last seat committed, mobile management controls reachable and full group disabled",
        flush=True,
    )
    p.context.close()


def test_full(server, sql, password, report):
    sql(
        "INSERT INTO friends(user_id,friend_id) VALUES ('team00','team51'),('team51','team00')"
    )
    with Console(server) as c:
        c.send("login team00 " + password)
        c.wait("登录成功 team00")
        c.send("invite 1 team51 1")
        c.wait("群成员已满")
        assert sql("SELECT COUNT(*) FROM group_members") == "51"
        assert sql("SELECT COUNT(*) FROM group_changes") == "1"
        report["full_rejected"] = True
        print("PASS Authenticated CLI cannot exceed 50 invitees plus owner", flush=True)


def test_legacy(server, password, expected):
    with Console(server) as guest:
        guest.send("login team51 " + password)
        guest.wait("登录成功 team51")
        guest.send("send team49 兼容性检查")
        guest.wait(expected)


def main():
    report = {"jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest()}
    with db() as d:

        def sql(q):
            return d.sql(q, FIX)

        password = secrets.token_hex(16)
        with Server(d) as s:
            prepare(sql, password)
            with sync_playwright() as pw:
                b = pw.chromium.launch(
                    channel="chrome",
                    headless=True,
                    args=["--disable-background-networking", "--no-first-run"],
                )
                try:
                    test_controls(b, s, sql, password, report)
                finally:
                    b.close()
            test_full(s, sql, password, report)
            test_legacy(s, password, "请先互加好友")
        with Server(d, more={"CHAT_SECURITY_FRIENDSONLY": "false"}) as legacy:
            test_legacy(legacy, password, "已保存 #")
        with Server(d) as strict:
            test_legacy(strict, password, "请先互加好友")
        assert sql("SELECT COUNT(*) FROM messages WHERE msg_type='PRIVATE_CHAT'") == "1"
        report["explicit_local_opt_out_then_strict_default"] = True
        print(
            "PASS Only the explicitly enabled local legacy run allows a new non-friend DM",
            flush=True,
        )
    assert not d.directory.exists()
    (w / "roster-limits-results.json").write_text(
        json.dumps(report, indent=2), encoding="utf8"
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:  # noqa: BLE001 - never export raw database or browser messages
        print(
            "FAIL",
            type(exc).__name__,
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith(
                    ("roster_limits.py", "flow.py", "interop.py", "isolated.py")
                )
            ],
        )
        raise SystemExit(1)
