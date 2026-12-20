"""Multi-context smoke test. All participants are disposable synthetic fixtures."""

import json
import sys
import time
import traceback
from secrets import token_hex

from buildchat import w
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, ui

url = None


def capture(page, name):
    page.screenshot(path=ui / (name + ".png"), animations="disabled")


def click(p, selector):
    p.locator(selector).click()


def button(p, name):
    p.get_by_role("button", name=name, exact=True).last.click()


def wait(p, selector):
    p.locator(selector).first.wait_for(state="visible")


def ready(p):
    wait(p, "#app:not([hidden])")


def signup(p, user, nick, pw, remember=True):
    p.goto(url)
    wait(p, "#authTitle")
    expect(p.locator("#authTitle")).to_have_text("欢迎回来")
    click(p, "#signup")
    p.fill("#account", user)
    p.fill("#nickname", nick)
    p.fill("#password", pw)
    click(p, "#enter")
    expect(p.locator("#authNotice")).to_contain_text("注册成功", timeout=5000)
    login(p, user, pw, remember)


def login(p, user, pw, remember=True):
    p.fill("#account", user)
    p.fill("#password", pw)
    p.set_checked("#remember", remember)
    click(p, "#enter")
    ready(p)


def add(p, user, note):
    click(p, "#plus")
    p.locator("#floating").get_by_text("添加好友").click()
    p.fill("#modal input[type=search]", user)
    button(p, "搜索")
    p.locator("#modal .person").filter(has_text=user).get_by_role(
        "button", name="添加"
    ).click()
    p.fill("#modal .field input", note)
    button(p, "发送申请")
    expect(p.locator("#modal")).not_to_be_visible()


def accept(p, note):
    click(p, "#contacts")
    click(p, ".newContacts")
    expect(p.locator("#modal")).to_contain_text(note)
    button(p, "同意")
    expect(p.locator("#modal")).not_to_be_visible()


def room(p, key):
    selector = '#list .row[data-key="' + key + '"]'
    click(p, selector)
    wait(p, "#room:not([hidden])")
    expect(p.locator(".retryHistory")).to_have_count(0)


def send(p, value):
    p.fill("#editor", value)
    click(p, "#send")
    expect(p.locator(".message.mine[data-id] .bubble").last).to_have_text(value)


def group(p, name, nick):
    click(p, "#plus")
    p.locator("#floating").get_by_text("创建群聊").click()
    p.fill("#modal .field input", name)
    p.locator(".memberCheck").filter(has_text=nick).click()
    button(p, "创建")
    expect(p.locator("#title strong")).to_have_text(name)


def themes(p):
    click(p, "#mode")
    p.wait_for_timeout(250)
    capture(p, "chat-dark")
    click(p, "#mode")
    p.set_viewport_size({"width": 390, "height": 844})
    p.wait_for_timeout(300)
    capture(p, "chat-phone")
    assert p.evaluate("document.documentElement.scrollWidth <= innerWidth")
    click(p, "#back")
    wait(p, ".side")
    capture(p, "list-phone")
    p.set_viewport_size({"width": 1380, "height": 848})


def session(b, errors):
    c = b.new_context(
        viewport={"width": 1380, "height": 848},
        locale="zh-CN",
        timezone_id="Asia/Shanghai",
    )
    p = c.new_page()
    p.set_default_timeout(5500)
    p.on("pageerror", lambda e: errors.append("JS " + str(e)[:155]))
    p.on(
        "console",
        lambda e: errors.append("log " + e.text[:145]) if e.type == "error" else None,
    )
    return p


def main():
    global url
    pw = token_hex(15)
    k = str(time.time_ns())[-8:]
    a = "a" + k
    b = "b" + k
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        errors = []
        p = session(browser, errors)
        q = session(browser, errors)
        try:
            p.goto(url)
            capture(p, "login")
            signup(p, a, "林知夏", pw)
            signup(q, b, "周予安", pw)
            print("registered", flush=True)
            add(p, b, "一起讨论周末的计划吧")
            accept(q, "一起讨论周末的计划吧")
            click(p, "#contacts")
            room(p, "p:" + b)
            room(q, "p:" + a)
            print("friends", flush=True)
            for actor, text in [
                (q, "周六想去湖边骑车，有空吗？"),
                (p, "好呀，我们从哪里出发？"),
                (q, "从北门出发，顺着绿道到灯塔。"),
                (q, "我带相机，你记得带水～ 📷"),
                (p, "没问题！那就九点见 👋"),
            ]:
                send(actor, text)
                other = q if actor is p else p
                expect(other.locator(".message:not(.mine) .bubble").last).to_have_text(
                    text
                )
            click(p, "#chats")
            p.wait_for_timeout(500)
            capture(p, "chat-preview")
            print("private", flush=True)
            send(q, '{"text":"下周"}')
            send(p, "这是第一行\n“第二行”  🙂")
            expect(q.locator(".message:not(.mine) .bubble").last).to_have_text(
                "这是第一行\n“第二行”  🙂"
            )
            p.fill("#editor", "给朋友保留的草稿")
            group(p, "周末骑行小队", "周予安")
            send(p, "群里再约下时间吧")
            click(q, "#contacts")
            q.locator(".row").filter(has_text="周末骑行小队").click()
            expect(q.locator(".message .bubble").last).to_have_text("群里再约下时间吧")
            send(q, "好呀")
            click(p, "#people")
            expect(p.locator("#drawer")).to_contain_text("周予安")
            p.keyboard.press("Escape")
            print("group", flush=True)
            room(p, "p:" + b)
            expect(p.locator("#editor")).to_have_value("给朋友保留的草稿")
            p.fill("#editor", "")
            click(p, "#detail")
            click(p, ".choice:nth-of-type(1) input")
            p.keyboard.press("Escape")
            click(p, "#detail")
            button(p, "隐藏会话")
            wait(p, ".hiddenChats")
            click(p, ".hiddenChats")
            button(p, "恢复")
            room(p, "p:" + b)
            click(p, "#history")
            p.fill("#drawer input", "第一行")
            expect(p.locator("#drawer .match")).to_have_count(1)
            p.keyboard.press("Escape")
            p.reload()
            ready(p)
            room(p, "p:" + b)
            expect(p.locator(".message .bubble")).to_have_count(7)
            print("history and restore", flush=True)
            themes(p)
            click(p, "#settings")
            button(p, "退出登录")
            button(p, "确认退出")
            expect(p.locator("#authNotice")).to_have_text("已退出登录")
            p.reload()
            expect(p.locator("#welcome")).to_be_visible()
            assert not errors, "browser errors"
            print("PASS browser flow", flush=True)
        except Exception as e:
            for actor, name in [(p, "flow-a"), (q, "flow-b")]:
                capture(actor, name)
                print(
                    name,
                    actor.locator(
                        "#authNotice, #toast, .dialogError, #network"
                    ).all_text_contents(),
                )
            print("failure", type(e).__name__, len(errors))
            print(
                "lines",
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith("flow.py")
                ],
            )
            sys.exit(1)
        finally:
            browser.close()


if __name__ == "__main__":
    with db() as d, Server(d) as server:
        url = server.base
        main()
        (w / "flow-results.json").write_text(
            json.dumps(
                {"two independent browser contexts, signup through logout": True}
            )
        )
