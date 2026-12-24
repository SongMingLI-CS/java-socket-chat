"""Desktop/handheld member lifecycle via three real browser contexts, never an external target."""

import hashlib
import json
import secrets
import traceback

import flow
from buildchat import w
from extended import held, hold, hooked, idle, latest, lines, release, until
from flow import (
    accept,
    add,
    button,
    capture,
    click,
    group,
    ready,
    room,
    send,
    signup,
    wait,
)
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar


def main():
    report = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "checks": [],
    }

    def done(label):
        print("PASS", label, flush=True)
        report["checks"].append(label)

    with db() as d, Server(d) as server, sync_playwright() as pw:
        b = pw.chromium.launch(
            channel="chrome",
            headless=True,
            args=["--disable-background-networking", "--no-first-run"],
        )
        errors = []
        flow.url = server.base
        p, q, z = [hooked(b, errors) for _ in range(3)]

        def sql(query):
            return d.sql(query, "chat_demo_test")

        def roster(people):
            click(p, "#people")
            expect(p.locator("#drawer .person")).to_have_count(people)

        def invite(lost=False):
            button(p, "邀请好友")
            wait(p, ".inviteList")
            p.fill("#modal input", "云")
            if not lost:
                expect(p.locator("#toast")).to_be_hidden()
                capture(p, "invite-friend")
            button(p, "邀请")
            if lost:
                hold(p, "GROUP_CHANGE_RESP")
            button(p, "确认邀请")
            if lost:
                held(p)
                p.reload()
                ready(p)
                click(p, "#pendingNotice")
                button(p, "核实成员操作")
                expect(p.locator("#pendingNotice")).to_be_hidden()
                expect(p.locator("#modal")).to_be_hidden()
            else:
                expect(p.locator("#drawer .person")).to_have_count(3)

        try:
            password = secrets.token_hex(15)
            report["chrome"] = b.version
            for actor, user, nick in [
                (p, "owner", "林知夏"),
                (q, "rider", "周予安"),
                (z, "cloud", "云朵"),
            ]:
                actor.set_default_timeout(10000)
                signup(actor, user, nick, password)
            add(p, "rider", "约好去骑行")
            accept(q, "约好去骑行")
            add(p, "cloud", "周末一起去吗")
            accept(z, "周末一起去吗")
            click(p, "#contacts")
            room(p, "p:cloud")
            send(p, "周末去东湖吧")
            room(z, "p:owner")
            latest(z, "周末去东湖吧")
            group(p, "东湖骑行小队", "周予安")
            send(p, "从北门走，我带一把打气筒。")
            room(q, "g:1")
            send(q, "那我去准备水壶。")
            latest(p, "那我去准备水壶。")
            roster(2)
            invite(True)
            assert sql("SELECT COUNT(*) FROM group_changes") == "1"
            assert sql("SELECT COUNT(*) FROM group_members") == "3"
            assert p.evaluate(
                "!sessionStorage.getItem('qingyu.change.owner') && probe.sent.GROUP_CHANGE_REQ===1"
            )
            done(
                "Invitation persisted once; hidden reply and reload recovered by actor-scoped status"
            )
            click(p, "#contacts")
            room(p, "g:1")
            click(z, "#chats")
            expect(z.locator('[data-key="g:1"]')).to_contain_text("你已加入群聊")
            room(z, "g:1")
            idle(z)
            assert not lines(z)
            send(p, "周日九点，东湖北门见！")
            latest(z, "周日九点，东湖北门见！")
            send(z, "收到，我带上相机 📷")
            group_key = z.locator(".message.mine[data-id]").last.get_attribute(
                "data-client"
            )
            latest(p, "收到，我带上相机 📷")
            assert len(lines(z)) == 2
            assert len(lines(p)) == 4
            roster(3)
            idle(p)
            expect(p.locator("#toast")).to_be_hidden()
            capture(p, "owner-roster")
            click(z, "#people")
            expect(z.locator("#drawer")).to_contain_text("本次入群")
            expect(z.locator("#drawer .removePerson")).to_have_count(0)
            expect(z.locator('#drawer [aria-label="添加周予安为好友"]')).to_be_visible()
            z.keyboard.press("Escape")
            done(
                "Newcomer sees only post-join messages; owner and member controls differ"
            )
            z.fill("#editor", "这条草稿会随群权限清空")
            idle(z)
            hold(z, "CHAT_HISTORY_RESP")
            room(z, "g:1")
            held(z)
            click(p, '#drawer [data-person="cloud"] .removePerson')
            button(p, "确认移出")
            expect(z.locator("#room")).to_be_hidden()
            expect(z.locator('[data-key="g:1"]')).to_have_count(0)
            release(z)
            idle(z)
            assert not lines(z) and not z.input_value("#editor")
            assert "我带上相机" not in z.locator("#app").text_content()
            done(
                "Removing an active member purges draft, bubbles and preview, even with an old page in flight"
            )
            p.keyboard.press("Escape")
            send(p, "只发给还在群里的人")
            z.set_viewport_size({"width": 390, "height": 800})
            roster(2)
            invite()
            room(z, "g:1")
            idle(z)
            assert not lines(z) and not z.input_value("#editor")
            send(q, "我们在地铁口等你")
            latest(z, "我们在地铁口等你")
            assert len(lines(z)) == 1
            click(z, "#people")
            expect(z.locator("#drawer .person")).to_have_count(3)
            capture(z, "mobile-roster")
            button(z, "退出群聊")
            button(z, "确认退群")
            expect(z.locator("#room")).to_be_hidden()
            expect(p.locator("#drawer .person")).to_have_count(2)
            assert (
                sql("SELECT GROUP_CONCAT(action ORDER BY change_id) FROM group_changes")
                == "invite,remove,invite,leave"
            )
            assert sql("SELECT COUNT(*) FROM group_read WHERE qq_id='cloud'") == "0"
            done(
                "Rejoining creates a fresh window; narrow screen voluntary leave updates the owner"
            )
            p.keyboard.press("Escape")
            room(p, "p:cloud")
            click(p, "#detail")
            button(p, "删除好友")
            button(p, "确认删除")
            wait(p, "#friendGate")
            click(z, "#chats")
            room(z, "p:owner")
            wait(z, "#friendGate")
            latest(z, "周末去东湖吧")
            assert z.locator("#editor").is_disabled()
            # A transient notification must not cover the remaining contact action.
            assert z.evaluate("""() => {
                const toast = document.querySelector('#toast');
                return toast.hidden || toast.getBoundingClientRect().bottom < document.querySelector('#friendGate').getBoundingClientRect().top;
            }""")
            expect(z.locator("#toast")).to_be_hidden()
            capture(z, "mobile-friend-required")
            click(z, "#gateAction")
            z.fill("#modal .field input", "重新加回")
            button(z, "发送申请")
            expect(z.locator("#gateText")).to_contain_text("等待")
            accept(p, "重新加回")
            expect(z.locator("#friendGate")).to_be_hidden()
            send(z, "重新加回后可以聊天啦")
            latest(p, "重新加回后可以聊天啦")
            assert not errors
            private_key = z.locator(".message.mine[data-id]").last.get_attribute(
                "data-client"
            )
            assert private_key and group_key
            z.evaluate(
                "keys=>sessionStorage.setItem('qingyu.pending.cloud',JSON.stringify(keys))",
                [group_key, private_key],
            )
            z.reload()
            ready(z)
            until(
                z,
                "probe.sent.MSG_STATUS_REQ>=2 && JSON.parse(sessionStorage.getItem('qingyu.pending.cloud')||'[]').length===1",
                timeout_ms=10000,
            )
            assert z.evaluate(
                "k=>JSON.parse(sessionStorage.getItem('qingyu.pending.cloud'))[0]===k",
                group_key,
            )
            click(z, "#pendingNotice")
            expect(z.locator("#modal")).to_contain_text("因群权限变化无法查询")
            button(z, "我已核对聊天记录")
            button(z, "清除提醒")
            expect(z.locator("#pendingNotice")).to_be_hidden()
            assert not errors and not z.evaluate(
                "probe.sent.PRIVATE_CHAT||probe.sent.GROUP_CHAT||0"
            )
            done(
                "An inaccessible receipt remains unresolved, a separate private receipt clears without resending"
            )
            done(
                "Unfriend protects new writes while retaining history; renewed consent unlocks both composers"
            )
            assert sql("SELECT COUNT(*) FROM group_changes") == "4"
            report.update(changes=4, browser_errors=len(errors))
            (w / "roster-results.json").write_text(
                json.dumps(report, ensure_ascii=False, indent=2), encoding="utf8"
            )
        except Exception as error:  # noqa: BLE001 - scrub diagnostics before reporting
            print(
                "FAIL",
                type(error).__name__,
                [
                    (x.name, x.lineno)
                    for x in traceback.extract_tb(error.__traceback__)
                    if x.filename.endswith(("roster.py", "flow.py", "extended.py"))
                ],
                len(errors),
                flush=True,
            )
            for page, tag in ((p, "p"), (q, "q"), (z, "z")):
                if page.locator("#app").is_visible():
                    capture(page, "failed-" + tag)
            raise SystemExit(1)
        finally:
            b.close()


if __name__ == "__main__":
    main()
