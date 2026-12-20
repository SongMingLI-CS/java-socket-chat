"""A reload can lose acknowledgements. Never send a second message or create a second group implicitly."""

import json
import sys
import traceback
from secrets import token_hex

import flow
from buildchat import w
from extended import held, hold, hooked, idle, latest, passed, report, until
from flow import accept, add, button, capture, click, ready, room, send, signup, wait
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server


def run(browser, s):
    flow.url = s.base
    errors = []
    p, q = hooked(browser, errors), hooked(browser, errors)
    pw = token_hex(16)
    signup(p, "sender", "小舟", pw)
    signup(q, "reader", "青禾", pw)
    add(p, "reader", "有空一起看书")
    accept(q, "有空一起看书")
    click(p, "#contacts")
    room(p, "p:reader")
    room(q, "p:sender")
    idle(p)

    def sql(stmt):
        return s.db.sql(stmt, "chat_demo_test")

    def count():
        return int(sql("SELECT count(*) FROM messages"))

    p.evaluate("probe.skipOnce=true")
    p.fill("#editor", "这条没有发出")
    click(p, "#send")
    until(p, "probe.sent.PRIVATE_CHAT===1")
    assert p.evaluate("""()=>{
      const pending = JSON.parse(sessionStorage.getItem('qingyu.pending.sender'));
      return pending.length===1 && /^[0-9a-f-]{36}$/.test(pending[0]) &&
        !JSON.stringify(sessionStorage).includes('这条没有发出');
    }""")
    p.reload()
    ready(p)
    until(p, "probe.stats.MSG_STATUS_RESP===1")
    expect(p.locator("#pendingNotice")).to_contain_text("1 条发送")
    click(p, "#pendingNotice")
    button(p, "再次核实")
    wait(p, "#modal .dialogError")
    capture(p, "recover-message")
    assert p.evaluate("probe.stats.MSG_STATUS_RESP===2 && !probe.sent.PRIVATE_CHAT")
    assert count() == 0
    passed(
        "no write on reload or manual status check; a miss stays visible without saving text"
    )
    p.keyboard.press("Escape")
    click(p, "#contacts")
    room(p, "p:reader")
    send(p, "这次顺利送达")
    latest(q, "这次顺利送达")
    p.reload()
    ready(p)
    until(p, "probe.stats.MSG_STATUS_RESP===1")
    expect(p.locator("#pendingNotice")).to_contain_text("1 条发送")
    assert count() == 1
    passed("a successful new send cannot overwrite a prior unknown ID across reload")
    click(p, "#pendingNotice")
    button(p, "我已核对聊天记录")
    button(p, "清除提醒")
    expect(p.locator("#pendingNotice")).to_be_hidden()
    assert p.evaluate("!sessionStorage.getItem('qingyu.pending.sender')")
    assert count() == 1
    passed("dismissing the alert is deliberate and does not delete stored messages")
    room(p, "p:reader")
    idle(p)
    hold(p, "MSG_ACK")
    p.fill("#editor", "已写入但我没收到回执")
    click(p, "#send")
    held(p)
    latest(q, "已写入但我没收到回执")
    p.reload()
    ready(p)
    until(p, "probe.stats.MSG_STATUS_RESP===1")
    expect(p.locator("#pendingNotice")).to_be_hidden()
    assert p.evaluate(
        "!sessionStorage.getItem('qingyu.pending.sender') && !probe.sent.PRIVATE_CHAT"
    )
    assert count() == 2
    passed(
        "confirmed after reload through read-only lookup, no additional content submission"
    )
    click(p, "#plus")
    p.locator("#floating").get_by_text("创建群聊").click()
    p.fill("#modal .field input", "读书搭子")
    p.locator(".memberCheck").filter(has_text="青禾").click()
    hold(p, "GROUP_CREATE_RESP")
    button(p, "创建")
    held(p)
    assert p.evaluate("""()=>{
      const value=JSON.parse(sessionStorage.getItem('qingyu.create.sender'));
      return value.length===1 && /^[0-9a-f-]{36}$/.test(value[0]) &&
        !JSON.stringify(sessionStorage).includes('读书搭子');
    }""")
    p.reload()
    ready(p)
    expect(p.locator("#pendingNotice")).to_contain_text("1 次建群")
    click(p, "#pendingNotice")
    capture(p, "recover-group")
    button(p, "核实建群结果")
    expect(p.locator("#title strong")).to_have_text("读书搭子")
    expect(p.locator("#pendingNotice")).to_be_hidden()
    assert p.evaluate(
        "!sessionStorage.getItem('qingyu.create.sender') && !probe.sent.GROUP_CREATE_REQ"
    )
    assert sql("SELECT count(*) FROM group_creation") == "1"
    assert sql("SELECT count(*) FROM group_members") == "2"
    assert sql("SELECT count(*) FROM chat_groups") == "1"
    passed(
        "lost create reply then reload: owner opens exactly one existing group without re-creating"
    )
    click(q, "#contacts")
    room(q, "g:1")
    send(p, "第三章一起看")
    latest(q, "第三章一起看")
    assert not errors
    passed("group usable by both members with no browser exceptions")


def main():
    with db() as d, Server(d) as server, sync_playwright() as pw:
        browser = pw.chromium.launch(
            channel="chrome",
            headless=True,
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:
            run(browser, server)
        except Exception as error:
            print(
                "FAIL",
                type(error).__name__,
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(error.__traceback__)
                    if x.filename.endswith(("recovery.py", "flow.py", "extended.py"))
                ],
            )
            server.show()
            sys.exit(1)
        finally:
            browser.close()
    (w / "recovery-results.json").write_text(
        json.dumps(report, indent=2), encoding="utf8"
    )


if __name__ == "__main__":
    main()
