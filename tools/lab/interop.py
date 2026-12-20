"""Exercise the actual console executable against browser and storage, using only the local lab."""

import json
import queue
import re
import subprocess as sp
import sys
import threading
import time
import traceback
from secrets import token_hex

import flow
from buildchat import env, java, w
from extended import (
    held,
    hold,
    hooked,
    idle,
    latest,
    passed,
    release,
    report,
)
from flow import accept, add, button, click, group, login, room, send, signup, wait
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, ui


class Console:
    def __init__(self, s):
        self.proc = sp.Popen(
            [
                java,
                "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8",
                "-Dchat.config.disableFiles=true",
                "-cp",
                str(s.jar),
                "com.chat.client.ClientMain",
            ],
            cwd=ui,
            env={**env, "CHAT_SERVER_SOCKET_PORT": str(s.tcp)},
            stdin=sp.PIPE,
            stdout=sp.PIPE,
            stderr=sp.STDOUT,
            creationflags=sp.CREATE_NO_WINDOW,
        )
        self.lines = queue.Queue()
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.proc.stdout:
            self.lines.put(line.decode("utf-8", "replace").strip())
        self.lines.put(None)

    def wait(self, term):
        end = time.monotonic() + 8
        while time.monotonic() < end:
            try:
                line = self.lines.get(timeout=max(0.02, end - time.monotonic()))
            except queue.Empty:
                break
            if line is None:
                break
            if term in line:
                return line
        raise AssertionError("console output did not match expected state")

    def send(self, text):
        self.proc.stdin.write((text + "\n").encode("utf-8"))
        self.proc.stdin.flush()

    def __enter__(self):
        self.wait("register")
        return self

    def __exit__(self, *exc):
        if self.proc.poll() is None:
            try:
                self.send("quit")
            except OSError:
                pass
            try:
                self.proc.wait(timeout=4)
            except sp.TimeoutExpired:
                self.proc.terminate()
                self.proc.wait(timeout=10)
        self.proc.stdin.close()
        self.proc.stdout.close()


def refresh_app(p):
    click(p, "#settings")
    button(p, "重新同步")


def run(s, b, errors):
    flow.url = s.base
    d = s.db

    def sql(q):
        return d.sql(q, "chat_demo_test")

    p = hooked(b, errors)
    pw = token_hex(14)
    signup(p, "webuser", "窗口同学", pw)
    with Console(s) as c:
        c.send("register termuser " + pw + " 终端同学")
        c.wait("注册成功")
        c.send("login termuser " + pw)
        c.wait("登录成功 termuser")
        passed("native executable registers and signs in on isolated TCP")
        c.send("send webuser 好友门槛")
        c.wait("请先互加好友")
        assert sql("SELECT COUNT(*) FROM messages") == "0"
        sql(
            "INSERT INTO friends(user_id,friend_id) VALUES ('termuser','webuser'),('webuser','termuser')"
        )
        refresh_app(p)
        idle(p)
        first = '{"课表":"中文 and English 👋"}'
        c.send("send webuser " + first)
        tag = c.wait("等待服务器确认").split()[-1]
        assert re.fullmatch("[a-f0-9-]{36}", tag)
        receipt = c.wait("已保存 #")
        c.send("status " + tag)
        assert c.wait("已保存 #") == receipt
        room(p, "p:termuser")
        latest(p, first)
        assert p.locator(".bubble").last.text_content() == first
        assert sql("select content from messages order by msg_id limit 1") == first
        passed(
            "native text and literal JSON roundtrip, receipt lookup agrees with ACK, database and browser"
        )
        send(p, "网页回复 你好，终端 🐈")
        c.wait("[webuser] 网页回复 你好，终端 🐈")
        c.send("history webuser 10")
        c.wait("termuser  " + first)
        c.wait("webuser  网页回复 你好，终端 🐈")
        passed("web to CLI and native history preserve authors and emoji")
        c.send("logout")
        c.wait("已退出，登录凭据已撤销")
        passed(
            "logout flushes final response and closes console with stdin open",
            c.proc.wait(timeout=7) == 0,
        )

    q = hooked(b, errors)
    q.goto(flow.url)
    login(q, "termuser", pw)
    sql("DELETE FROM friends")
    refresh_app(p)
    idle(p)
    add(p, "termuser", "一起上课吧")
    accept(q, "一起上课吧")
    click(p, "#contacts")
    room(p, "p:termuser")
    group(p, "复习小组", "终端同学")
    send(p, "仅群内可见")
    click(p, "#chats")
    idle(p)
    room(p, "p:termuser")
    idle(p)
    # Real SQL failure only on our disposable database. Private rows must not collapse to zero.
    sql("RENAME TABLE friends TO lab_friends_paused")
    try:
        refresh_app(p)
        wait(p, "#refreshWarning")
        click(p, "#contacts")
        expect(p.locator('[data-key="p:termuser"]')).to_contain_text("终端同学")
        click(p, "#chats")
        latest(p, "网页回复 你好，终端 🐈")
        passed(
            "temporary SQL failure retains contact and private timeline with retry warning"
        )
    finally:
        sql("RENAME TABLE lab_friends_paused TO friends")
    click(p, "#refreshWarning")
    expect(p.locator("#refreshWarning")).to_be_hidden()
    room(p, "g:1")
    latest(p, "仅群内可见")
    idle(p)
    # Hold an old authorized summary, change membership in the test fixture,
    # then obtain a definitive denial via the actual members pane.
    hold(p, "CONVERSATION_LIST_RESP")
    refresh_app(p)
    held(p)
    sql("DELETE FROM group_members WHERE group_id=1 AND qq_id='webuser'")
    click(p, "#people")
    expect(p.locator("#room")).to_be_hidden()
    assert not p.locator(".bubble").count()
    release(p)
    idle(p)
    expect(p.locator('[data-key="g:1"]')).to_have_count(0)
    expect(p.locator("#drawer")).to_be_hidden()
    passed("stale authorized summary cannot repopulate group after member denial")
    sql("INSERT INTO group_members(group_id,qq_id) VALUES (1,'webuser')")
    refresh_app(p)
    room(p, "g:1")
    latest(p, "仅群内可见")
    idle(p)
    hold(p, "CHAT_HISTORY_RESP")
    room(p, "g:1")
    held(p)
    sql("RENAME TABLE group_members TO lab_members_paused")
    try:
        click(p, "#people")
        expect(p.locator("#room")).to_be_hidden()
        release(p)
        wait(p, "#refreshWarning")
        idle(p)
        expect(p.locator('[data-key="g:1"]')).to_have_count(0)
        assert "仅群内可见" not in p.locator("#app").text_content()
        expect(p.locator('[data-key="p:termuser"]')).to_have_count(1)
        passed(
            "membership SQL unavailable: stale history, drawer and group preview gone, private row retained"
        )
    finally:
        sql("RENAME TABLE lab_members_paused TO group_members")
    click(p, "#refreshWarning")
    room(p, "g:1")
    latest(p, "仅群内可见")
    passed("retry after SQL restoration reloads authorized group")
    with Console(s) as c:
        c.send("login termuser " + pw)
        c.wait("登录成功 termuser")
        expect(q.locator("#welcome")).to_be_visible()
        c.send("friends")
        c.wait("webuser  窗口同学")
        c.send("group 1 终端的群消息")
        c.wait("已保存 #")
        latest(p, "终端的群消息")
        send(p, "这是群回复")
        c.wait("[webuser] 这是群回复")
        c.send("ghistory 1")
        for line in ["仅群内可见", "终端的群消息", "这是群回复"]:
            c.wait(line)
        passed(
            "new CLI session replaces browser, friend listing and group chat work in both directions"
        )
        login(q, "termuser", pw)
        c.wait("连接已断开")
        passed(
            "native reader terminates after replacement without a console keystroke",
            c.proc.wait(timeout=5) == 0,
        )
        idle(q)
        room(q, "g:1")
        latest(q, "这是群回复")

    # All roster actions below go over the real console protocol, including stale versions.
    def change(console, command, expected):
        console.send(command)
        key = console.wait("成员操作号 ").split()[-1]
        assert re.fullmatch("[a-f0-9-]{36}", key)
        console.wait(expected)
        return key

    with Console(s) as owner, Console(s) as guest:
        guest.send("register newguest " + pw + " 新成员")
        guest.wait("注册成功")
        guest.send("login newguest " + pw)
        guest.wait("登录成功 newguest")
        owner.send("login webuser " + pw)
        owner.wait("登录成功 webuser")
        owner.send("groups")
        owner.wait("群 1 复习小组")
        owner.send("members 1")
        owner.wait("名单版本 0")
        owner.wait("成员 webuser")
        owner.wait("成员 termuser")
        rejected = change(owner, "invite 1 newguest 0", "好友")
        owner.send("change " + rejected)
        owner.wait("暂未查到该操作")
        assert sql("SELECT COUNT(*) FROM group_changes") == "0"
        sql(
            "INSERT INTO friends(user_id,friend_id) VALUES ('newguest','webuser'),('webuser','newguest')"
        )
        accepted = change(owner, "invite 1 newguest 0", "操作已保存，版本 1")
        owner.send("change " + accepted)
        owner.wait("操作已保存，版本 1")
        guest.wait("群成员已变更")
        guest.send("change " + accepted)
        guest.wait("暂未查到该操作")
        guest.send("members 1")
        guest.wait("名单版本 1")
        guest.wait("成员 newguest")
        change(guest, "remove 1 termuser 1", "只有群主可管理成员")
        change(owner, "remove 1 newguest 0", "名单已变更")
        assert sql("SELECT COUNT(*) FROM group_members WHERE group_id=1") == "3"
        passed(
            "CLI members, friends-only invitation, private operation receipts and stale roster rejection"
        )
        owner.send("group 1 新成员可见")
        owner.wait("已保存 #")
        guest.wait("[webuser] 新成员可见")
        change(owner, "remove 1 newguest 1", "操作已保存，版本 2")
        guest.wait("群成员已变更")
        change(owner, "invite 1 newguest 2", "操作已保存，版本 3")
        guest.wait("群成员已变更")
        owner.send("group 1 再次入群可见")
        owner.wait("已保存 #")
        guest.wait("[webuser] 再次入群可见")
        guest.send("ghistory 1")
        # The first webuser history line must already be the post-rejoin one.
        assert guest.wait("webuser  ") == "webuser  再次入群可见"
        left = change(guest, "leave 1 3", "操作已保存，版本 4")
        owner.wait("群成员已变更")
        guest.send("change " + left)
        guest.wait("操作已保存，版本 4")
        owner.send("members 1")
        owner.wait("名单版本 4")
        assert sql("SELECT COUNT(*) FROM group_members WHERE group_id=1") == "2"
        assert sql("SELECT COUNT(*) FROM group_changes") == "4"
        passed(
            "CLI removal and rejoin start a new history window; voluntary leave remains verifiable"
        )
    assert not errors
    passed("clean browser console across native and WebSocket session changes")


def main():
    errors = []
    with db() as d, Server(d) as s, sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:
            run(s, browser, errors)
        except BaseException as e:
            print(
                "FAIL",
                type(e).__name__,
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith(("flow.py", "interop.py", "extended.py"))
                ],
                len(errors),
                flush=True,
            )
            for ctx in browser.contexts:
                for pg in ctx.pages:
                    if pg.url.startswith(s.base):
                        print(
                            pg.locator(
                                "#authNotice,#toast,.dialogError,#refreshWarning:visible"
                            ).all_text_contents()
                        )
            s.show()
            sys.exit(1)
        finally:
            browser.close()
    (w / "interop-results.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8"
    )


if __name__ == "__main__":
    main()
