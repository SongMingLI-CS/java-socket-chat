"""Run the normal live browser flow, then exercise controls with additional synthetic history."""

import json
import re
import sys
import traceback
from secrets import token_hex

import flow
from buildchat import w
from extended import idle, latest, passed, report
from flow import accept, add, button, capture, click, room, send, session, signup
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server


def profile(p, i, sig):
    click(p, "#self")
    p.locator("#modal .picker button").nth(i).click()
    p.locator("#modal .field input").nth(1).fill(sig)
    button(p, "保存")
    expect(p.locator("#modal")).not_to_be_visible()


def show(s, b, errors):
    flow.url = s.base

    def sql(stmt):
        return s.db.sql(stmt, "chat_demo_test")

    p = session(b, errors)
    q = session(b, errors)
    pw = token_hex(15)
    p.goto(flow.url)
    capture(p, "welcome")
    click(p, "#signup")
    capture(p, "create-account")
    signup(p, "azuki", "林知夏", pw)
    signup(q, "haru", "周予安", pw)
    profile(p, 0, "见面聊，也在线聊。")
    add(p, "haru", "我们周末去骑行吧")
    accept(q, "我们周末去骑行吧")
    click(p, "#contacts")
    room(p, "p:haru")
    room(q, "p:azuki")
    profile(q, 5, "天气晴，适合踩单车")
    expect(p.locator("#title .subhead")).to_contain_text("天气晴")
    passed("profile edits arrive live, avatar and signature are local")
    from fixtures import add_history

    add_history(sql)
    click(p, "#settings")
    button(p, "重新同步")
    expect(p.locator("#list .row")).to_have_count(9)
    click(p, "#plus")
    p.locator("#floating").get_by_text("创建群聊").click()
    p.fill("#modal .field input", "周末骑行小队")
    for nick in ("周予安", "陈一一", "陆沉", "许小满"):
        p.locator(".memberCheck").filter(has_text=nick).click()
    p.locator("#modal .members").evaluate("list=>list.scrollTop=0")
    expect(p.locator("#toast")).to_be_hidden()
    capture(p, "new-group")
    button(p, "创建")
    expect(p.locator("#title strong")).to_have_text("周末骑行小队")
    send(p, "明天上午九点，北门集合 🚲")
    click(q, "#contacts")
    room(q, "g:2")
    send(q, "我带相机，给大家拍照！")
    latest(p, "我带相机，给大家拍照！")
    send(p, "好呀，记得带水和头盔。")
    click(p, "#chats")
    idle(p)
    click(p, "#detail")
    click(p, ".choice:nth-of-type(1) input")
    p.keyboard.press("Escape")
    expect(p.locator('[data-key="g:2"]')).to_have_class(re.compile("pinned"))
    room(p, "p:sail")
    p.fill("#editor", "晚点把路线发给你")
    click(p, "#contacts")
    room(p, "p:haru")
    room(q, "p:azuki")
    click(p, "#chats")
    for actor, txt in [
        (q, "知夏，明天还去湖边骑车吗？"),
        (p, "去呀！我刚看了天气预报，明天是晴天 ☀️"),
        (q, "太好了，那我们沿着绿道骑到白塔吧。"),
        (q, "上次路过的小店还记得吗？听说新出了桃子冰茶 🍑"),
        (p, "记得，门口有两只猫的那家！"),
        (p, "我们九点从北门出发，正好赶上开门。"),
        (q, "好，明天见！我带上相机 📷"),
    ]:
        send(actor, txt)
        latest(q if actor == p else p, txt)
    p.fill("#editor", "明天见呀")
    click(p, "#emoji")
    button(p, "👋")
    expect(p.locator("#editor")).to_have_value("明天见呀👋")
    idle(p)
    p.wait_for_timeout(2000)
    capture(p, "desktop")
    assert p.locator("#list .pinned").count() == 1
    assert p.locator("#list .row").count() == 10
    expect(p.locator("#chats i")).to_have_text("3")
    click(p, "#mode")
    p.wait_for_timeout(270)
    capture(p, "night")
    click(p, "#mode")
    click(p, "#emoji")
    capture(p, "emoji-picker")
    p.keyboard.press("Escape")
    p.locator("#messages .message:not(.mine) .faceButton").first.click()
    expect(p.locator("#modal")).to_contain_text("周予安")
    expect(p.locator("#modal")).to_contain_text("天气晴")
    p.keyboard.press("Escape")
    passed("10 conversations: pin, quiet badge, unsent draft, profile, emoji and theme")
    p.keyboard.press("Control+f")
    p.fill("#drawer input", "天气")
    expect(p.locator("#drawer .match")).to_have_count(1)
    capture(p, "history-search")
    click(p, "#drawer .match")
    expect(p.locator(".flash")).to_have_count(1)
    p.keyboard.press("Control+k")
    p.keyboard.type("coco")
    p.keyboard.press("ArrowDown")
    p.keyboard.press("Enter")
    expect(p.locator("#title strong")).to_have_text("许小满")
    room(p, "p:haru")
    expect(p.locator("#editor")).to_have_value("明天见呀👋")

    def size():
        return p.locator("#composer").bounding_box()["height"]

    old = size()
    bar = p.locator("#divider").bounding_box()
    x = bar["x"] + bar["width"] / 2
    y = bar["y"] + 5
    p.mouse.move(x, y)
    p.mouse.down()
    p.mouse.move(x, y - 64, steps=7)
    p.mouse.up()
    assert size() > old + 52
    room(p, "p:peach")
    room(p, "p:haru")
    assert size() > old + 52
    p.locator("#divider").dblclick()
    assert abs(size() - old) < 2
    passed("keyboard contact search, history location, drag and reset input height")
    p.set_viewport_size({"width": 390, "height": 844})
    p.wait_for_timeout(1950)
    capture(p, "mobile-chat")
    click(p, "#back")
    expect(p.locator('[data-key="p:haru"]')).to_contain_text("[草稿]")
    capture(p, "mobile-list")
    for width, height in ((320, 640), (393, 852), (768, 600), (1024, 700), (1440, 900)):
        p.set_viewport_size({"width": width, "height": height})
        room(p, "p:haru")
        assert p.evaluate(
            'document.documentElement.scrollWidth<=innerWidth && document.querySelector("#log").scrollWidth<=document.querySelector("#log").clientWidth'
        )
        assert p.locator("#send").bounding_box()["y"] + 28 <= height
        if width <= 760:
            click(p, "#back")
    passed("five viewport widths (browser emulation only)")
    p.set_viewport_size({"width": 1380, "height": 848})
    room(p, "g:2")
    idle(p)
    click(p, "#people")
    expect(p.locator("#drawer .person")).to_have_count(5)
    assert p.evaluate(
        'document.querySelector("#messages .mine .bubble").getBoundingClientRect().right < document.querySelector("#drawer").getBoundingClientRect().left'
    )
    capture(p, "group")
    p.keyboard.press("Escape")
    click(p, "#contacts")
    capture(p, "contacts")
    room(p, "p:haru")
    click(p, "#quote")
    expect(p.locator("#quoteBar")).to_contain_text("周予安")
    click(p, "#send")
    expect(q.locator(".message .bubble").last).to_contain_text("明天见呀👋")
    expect(q.locator(".message .bubble").last).to_contain_text("我带上相机")
    passed("real group members and quote sent as visible plain text")
    assert not errors


def main():
    with db() as d, Server(d) as s, sync_playwright() as playwright:
        browser = playwright.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        errors = []
        try:
            show(s, browser, errors)
        except Exception as e:
            print(
                "FAIL",
                type(e).__name__,
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith(("showcase.py", "flow.py"))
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
                        capture(pg, "ui-failure-" + str(i))
            s.show()
            sys.exit(1)
        finally:
            browser.close()
    (w / "ui-results.json").write_text(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
