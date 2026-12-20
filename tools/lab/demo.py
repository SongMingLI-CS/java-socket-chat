"""Disposable, local Windows demo. No saved browser profile, existing database or configuration."""

import argparse
import json
import secrets
import sys
import webbrowser

from buildchat import w
from fixtures import add_history
from isolated import db
from run_local import Server


def populate(d, group_mode=False):
    # Neither the test password nor an actual user record is printed or written to the console.
    # Only the demo participants can log in. Each gets its own random salt.
    from base64 import urlsafe_b64encode
    from hashlib import pbkdf2_hmac

    password = secrets.token_hex(18)

    def encode(v):
        return urlsafe_b64encode(v).decode("ascii").rstrip("=")

    def hash_one():
        salt = secrets.token_bytes(16)
        derived = pbkdf2_hmac("sha256", password.encode("ascii"), salt, 600000, 32)
        return "pbkdf2-sha256$600000$" + encode(salt) + "$" + encode(derived)

    def sql(stmt):
        return d.sql(stmt, "chat_demo_test")

    assert sql("SELECT COUNT(*) FROM users") == "0"
    sql(f"""INSERT INTO users(qq_id,nickname,avatar_url,signature,password) VALUES
    ('azuki','林知夏','preset:0','见面聊，也在线聊。','{hash_one()}'),
    ('haru','周予安','preset:5','天气晴，适合踩单车','{hash_one()}');
    INSERT INTO friends(user_id,friend_id) VALUES ('azuki','haru'),('haru','azuki');""")
    add_history(sql)
    if group_mode:
        # A friend of the owner who has never joined the cycling group.
        sql(f"UPDATE users SET password='{hash_one()}' WHERE qq_id='cloud'")

    sql("""INSERT INTO chat_groups(name,owner_id) VALUES ('周末骑行小队','azuki');
    INSERT INTO group_members(group_id,qq_id) VALUES(2,'azuki'),(2,'haru'),(2,'peach'),(2,'sail'),(2,'coco');
    INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read) VALUES
    ('azuki','2','明天上午九点，北门集合 🚲','GROUP_CHAT',NOW()-INTERVAL 6 MINUTE,0),
    ('haru','2','我带相机，给大家拍照！','GROUP_CHAT',NOW()-INTERVAL 6 MINUTE,0),
    ('azuki','2','好呀，记得带水和头盔。','GROUP_CHAT',NOW()-INTERVAL 6 MINUTE,0),
    ('haru','azuki','知夏，明天还去湖边骑车吗？','PRIVATE_CHAT',NOW()-INTERVAL 4 MINUTE,1),
    ('azuki','haru','去呀！我刚看了天气预报，明天是晴天 ☀️','PRIVATE_CHAT',NOW()-INTERVAL 4 MINUTE,1),
    ('haru','azuki','太好了，那我们沿着绿道骑到白塔吧。','PRIVATE_CHAT',NOW()-INTERVAL 3 MINUTE,1),
    ('haru','azuki','上次路过的小店还记得吗？听说新出了桃子冰茶 🍑','PRIVATE_CHAT',NOW()-INTERVAL 3 MINUTE,1),
    ('azuki','haru','记得，门口有两只猫的那家！','PRIVATE_CHAT',NOW()-INTERVAL 2 MINUTE,1),
    ('azuki','haru','我们九点从北门出发，正好赶上开门。','PRIVATE_CHAT',NOW()-INTERVAL 2 MINUTE,1),
    ('haru','azuki','好，明天见！我带上相机 📷','PRIVATE_CHAT',NOW()-INTERVAL 1 MINUTE,1);
    INSERT INTO conversation_pref(user_id,is_group,peer_id,pinned) VALUES('azuki',1,'2',1);
    INSERT INTO group_read(group_id,qq_id,last_msg_id) SELECT 2,'azuki',MAX(msg_id) FROM messages WHERE msg_type='GROUP_CHAT' AND to_id='2';""")
    return password


def group_tour(s, owner, member, invited, check, expect):
    """Open three independent contexts. In interactive mode let the user control the invite."""
    for p in (member, owner):
        p.click('[data-key="g:2"]')
        expect(p.locator("#title")).to_contain_text("周末骑行小队")
        expect(p.locator(".message[data-id] .bubble")).to_have_count(3)
    owner.click("#people")
    expect(owner.locator("#drawer .person")).to_have_count(5)
    expect(invited.locator('[data-key="g:2"]')).to_have_count(0)
    if not check:
        print("已打开三个体验窗口。群主林知夏、成员周予安和好友程屿各有独立会话。")
        print(
            "在群成员面板中邀请程屿，再到程屿的窗口点开「周末骑行小队」，核对入群前后能看到的消息。"
        )
        return

    def invite():
        owner.get_by_role("button", name="邀请好友", exact=True).click()
        owner.fill("#modal input", "程屿")
        owner.get_by_role("button", name="邀请", exact=True).click()
        owner.get_by_role("button", name="确认邀请", exact=True).click()
        expect(owner.locator("#drawer .person")).to_have_count(6)
        invited.click('[data-key="g:2"]')
        expect(invited.locator("#title")).to_contain_text("周末骑行小队")
        expect(invited.locator("#messages .begin")).to_contain_text("还没有消息")
        expect(invited.locator(".bubble")).to_have_count(0)

    def send(sender, text):
        sender.fill("#editor", text)
        sender.click("#send")
        for p in (owner, member, invited):
            expect(p.locator(".message[data-id] .bubble").last).to_have_text(text)

    invite()
    send(member, "欢迎加入骑行小队")
    send(invited, "周末见！")
    expect(invited.locator(".bubble")).to_have_count(2)
    invited.click("#people")
    invited.get_by_role("button", name="退出群聊", exact=True).click()
    invited.get_by_role("button", name="确认退群", exact=True).click()
    expect(invited.locator("#room")).to_be_hidden()
    expect(owner.locator("#drawer .person")).to_have_count(5)
    invite()
    send(member, "集合点换到南门")
    expect(owner.locator(".bubble")).to_have_count(6)
    expect(invited.locator(".bubble")).to_have_count(1)
    assert (
        s.db.sql(
            "SELECT GROUP_CONCAT(action ORDER BY change_id) FROM group_changes WHERE group_id=2",
            "chat_demo_test",
        )
        == "invite,leave,invite"
    )
    assert s.db.sql("SELECT COUNT(*) FROM message_request", "chat_demo_test") == "3"
    print(
        "PASS group tour, three participants, leave, fresh rejoin, three live messages",
        flush=True,
    )


def pair(s, check, group_mode=False):
    from playwright.sync_api import expect, sync_playwright

    with sync_playwright() as pw:
        try:
            browser = pw.chromium.launch(
                channel="chrome",
                headless=check,
                args=[
                    "--disable-background-networking",
                    "--no-first-run",
                    "--disable-extensions",
                ],
            )
        except Exception:
            if check or group_mode:
                raise
            print("未发现可用的 Chrome，将启动空白聊天室。")
            return False
        try:
            password = populate(s.db, group_mode)

            def enter(me, other, temporary_password):
                ctx = (
                    browser.new_context(locale="zh-CN", no_viewport=True)
                    if not check
                    else browser.new_context(
                        locale="zh-CN", viewport={"width": 1360, "height": 820}
                    )
                )
                page = ctx.new_page()
                page.set_default_timeout(10000)
                page.goto(s.base)
                page.fill("#account", me)
                page.fill("#password", temporary_password)
                page.check("#remember")
                page.click("#enter")
                page.click('[data-key="p:' + other + '"]')
                expect(page.locator(".bubble")).to_have_count(2 if me == "cloud" else 7)
                return page

            q = enter("haru", "azuki", password)
            p = enter("azuki", "haru", password)
            z = enter("cloud", "azuki", password) if group_mode else None
            del password
            if group_mode:
                group_tour(s, p, q, z, check, expect)
                if check:
                    return True
            elif check:
                expect(p.locator("#list .row")).to_have_count(10)
                expect(p.locator("#title")).to_contain_text("在线")
                for author, peer, body in [
                    (p, q, "从第一个窗口发送"),
                    (q, p, "第二个窗口收到啦"),
                ]:
                    author.fill("#editor", body)
                    author.click("#send")
                    expect(peer.locator(".message[data-id] .bubble").last).to_have_text(
                        body
                    )
                assert (
                    s.db.sql("select count(*) from message_request", "chat_demo_test")
                    == "2"
                )
                print(
                    "PASS demo pair, ten conversations and two live replies", flush=True
                )
                return True
            if not group_mode:
                print("已打开两个独立的 Chrome 窗口，林知夏与周予安可直接互发。")
            print(
                "所有初始会话均为示例。请勿输入真实隐私内容。关闭全部体验窗口后自动清理。"
            )
            while browser.is_connected() and s.p.poll() is None:
                pages = [
                    pg
                    for ctx in browser.contexts
                    for pg in ctx.pages
                    if not pg.is_closed()
                ]
                if not pages:
                    break
                try:
                    pages[0].wait_for_timeout(500)
                except Exception:
                    if browser.is_connected() and not pages[0].is_closed():
                        raise
            return True
        finally:
            if browser.is_connected():
                browser.close()


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument(
        "--group",
        action="store_true",
        help="two members and one future member in three Chrome windows",
    )
    modes.add_argument(
        "--empty", action="store_true", help="start a blank lab in the default browser"
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="verify the flow in headless Chrome and exit",
    )
    args = parser.parse_args()
    print("轻语 1.5.0 · 本机临时体验，关闭后清除本次数据库。正在准备…", flush=True)
    with db() as d, Server(d, more={"CHAT_SERVER_SOCKET_ENABLED": "false"}) as s:
        launched = False
        if not args.empty:
            try:
                launched = pair(s, args.check, args.group)
            except ModuleNotFoundError as e:
                if args.check or args.group or not e.name.startswith("playwright"):
                    raise
                print("未找到 Playwright，将启动空白聊天室。")
        if not launched:
            if args.check:
                assert "注册新账号" in s.get().decode("utf8")
                assert d.sql("SELECT COUNT(*) FROM users", "chat_demo_test") == "0"
            else:
                print("空白临时聊天室已就绪，请注册测试账号，勿使用日常密码。", s.base)
                webbrowser.open(s.base)
                input("按回车停止并清除临时数据库。")
    if args.check:
        assert s.p.returncode == 0 and not d.directory.exists()
        (w / "demo-results.json").write_text(
            json.dumps(
                {
                    "pair": launched and not args.group,
                    "group": args.group,
                    "temporary_database_removed": True,
                    "exit": 0,
                }
            )
        )
    print("体验已结束，临时数据库已清理。", flush=True)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已取消体验。")
    except Exception as exc:
        import traceback

        print(
            "体验未启动或意外中止",
            type(exc).__name__,
            [
                x.lineno
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith("demo.py")
            ],
        )
        sys.exit(1)
