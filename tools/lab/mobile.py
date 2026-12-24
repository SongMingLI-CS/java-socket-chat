"""Touch/viewport and text composition simulations, never a claim of physical-device testing."""

import argparse
import hashlib
import json
import secrets
import traceback

import flow
from buildchat import w
from extended import PROBE, ids, latest, sql_wait, until
from flow import capture, login, room, wait
from isolated import db
from playwright.sync_api import expect, sync_playwright
from run_local import Server, jar

MEASURE = """()=>{
  const get=id=>document.getElementById(id),rect=id=>get(id).getBoundingClientRect();
  const visible=id=>{const r=rect(id);return r.height>0&&r.width>0&&r.x>=-1&&r.right<=innerWidth+1&&
    r.top>=-1&&r.bottom<=(window.visualViewport?.height||innerHeight)+2;};
  const overflow=['room','composer','log','messages'].filter(id=>get(id).scrollWidth>get(id).clientWidth+2);
  return {layout:[innerWidth,innerHeight],visual:[visualViewport.width,visualViewport.height],
    scale:visualViewport.scale,coarse:matchMedia('(pointer:coarse)').matches,
    editor_height:rect('editor').height, log_height:rect('log').height,
    editor_visible:visible('editor'), send_visible:visible('send'),overflow,
    drawer_width:rect('drawer').width};
}"""


def run_case(pw, server, engine, i, sql):
    launch = {"headless": True}
    if engine in ("chrome", "msedge"):
        kind = pw.chromium
        launch.update(
            channel=engine, args=["--disable-background-networking", "--no-first-run"]
        )
    else:
        kind = getattr(pw, engine)
    b = kind.launch(**launch)
    report = {"engine": engine, "version": b.version, "layouts": {}, "checks": []}
    errors = []
    nick = f"小鹿{i}"
    me = f"touch{i}"
    other = f"friend{i}"
    password = secrets.token_hex(14)
    digest = hashlib.sha256(password.encode()).hexdigest()
    sql(f"""INSERT INTO users(qq_id,nickname,password,avatar_url) VALUES
    ('{me}','{nick}','{digest}','preset:3'),('{other}','林知夏','disabled','preset:9');
    INSERT INTO friends(user_id,friend_id) VALUES ('{me}','{other}'),('{other}','{me}');
    INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read)
    VALUES('{other}','{me}','拍到日落了！🌅','PRIVATE_CHAT',NOW()-INTERVAL 4 MINUTE,0),
          ('{other}','{me}','周末要不要一起去看展？','PRIVATE_CHAT',NOW()-INTERVAL 1 MINUTE,0);
    """)
    options = {
        "viewport": {"width": 390, "height": 844},
        "has_touch": True,
        "locale": "zh-CN",
        "timezone_id": "Asia/Shanghai",
        "device_scale_factor": 1.5,
        "reduced_motion": "reduce",
    }
    if engine != "firefox":
        options.update(is_mobile=True)
    ctx = b.new_context(**options)
    p = ctx.new_page()
    p.on("pageerror", lambda e: errors.append(type(e).__name__))
    p.set_default_timeout(10000)
    p.add_init_script(PROBE)

    def dimensions(label, width, height):
        p.set_viewport_size({"width": width, "height": height})
        p.wait_for_timeout(220)
        reading = report["layouts"][label] = p.evaluate(MEASURE)
        assert (
            not reading["overflow"]
            and reading["editor_visible"]
            and reading["send_visible"]
        )
        assert reading["editor_height"] >= 24 and reading["log_height"] >= 85

    def check(label):
        print("PASS", engine, label, flush=True)
        report["checks"].append(label)

    try:
        p.goto(server.base)
        login(p, me, password)
        key = "p:" + other
        room(p, key)
        latest(p, "周末要不要一起去看展？")
        sql_wait(
            p, sql, f"SELECT COUNT(*) FROM messages WHERE to_id='{me}' AND is_read=0", 0
        )
        p.tap("#editor")
        p.evaluate("""()=>{
            const field=document.querySelector('#editor');
            field.dispatchEvent(new CompositionEvent('compositionstart',{data:'zh'}));
            field.value='周末好呀';
            field.dispatchEvent(new Event('input',{bubbles:true}));
            field.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',isComposing:true,bubbles:true}));
            field.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));
        }""")
        assert p.locator("#send").is_disabled() and not p.evaluate(
            "probe.sent.PRIVATE_CHAT||0"
        )
        p.evaluate(
            "document.querySelector('#editor').dispatchEvent(new CompositionEvent('compositionend',{data:'周末好呀'}))"
        )
        expect(p.locator("#send")).to_be_enabled()
        p.press("#editor", "Shift+Enter")
        p.keyboard.insert_text("我想去看摄影展 📷")
        p.tap("#send")
        latest(p, "周末好呀\n我想去看摄影展 📷")
        assert p.evaluate("probe.sent.PRIVATE_CHAT") == 1
        check("composition events block both Enter variants, one multiline touch send")
        p.fill("#editor", "约在下午两点吧")
        dimensions("portrait", 390, 844)
        capture(p, engine + "-portrait")
        dimensions("small", 320, 568)
        dimensions("reduced", 360, 358)
        capture(p, engine + "-reduced")
        p.tap("#quote")
        wait(p, "#quoteBar")
        dimensions("quote", 360, 358)
        p.tap("#quoteBar button")
        dimensions("landscape", 844, 390)
        dimensions("tablet", 768, 1024)
        dimensions("back", 390, 844)
        expect(p.locator("#editor")).to_have_value("约在下午两点吧")
        check(
            "small, keyboard-like reduced height, quote, landscape and tablet preserve draft"
        )
        if engine in ("chrome", "msedge"):
            control = ctx.new_cdp_session(p)
            control.send("Emulation.setPageScaleFactor", {"pageScaleFactor": 1.5})
            until(p, "visualViewport.scale > 1.4", timeout_ms=10000)
            assert p.input_value("#editor") == "约在下午两点吧"
            control.send("Emulation.setPageScaleFactor", {"pageScaleFactor": 1})
            until(p, "visualViewport.scale < 1.1", timeout_ms=10000)
            control.send("Page.setWebLifecycleState", {"state": "frozen"})
            control.send("Page.setWebLifecycleState", {"state": "active"})
            check("Chromium visual zoom and freeze/resume simulation")
        p.tap("#back")
        wait(p, ".side")
        expect(p.locator("#list")).to_contain_text("草稿")
        p.tap("#mode")
        p.tap('[data-key="' + key + '"]')
        expect(p.locator("#editor")).to_have_value("约在下午两点吧")
        p.evaluate("probe.disconnect()")
        wait(p, "#connection")
        expect(p.locator("#editor")).to_be_disabled()
        expect(p.locator("#connection")).to_be_hidden(timeout=14000)
        expect(p.locator("#editor")).to_be_enabled()
        expect(p.locator("#editor")).to_have_value("约在下午两点吧")
        p.tap("#send")
        latest(p, "约在下午两点吧")
        expect(p.locator("#messages .message[data-id]")).to_have_count(4)
        assert len(set(ids(p))) == 4
        capture(p, engine + "-dark")
        check(
            "touch navigation and dark mode, socket loss, resume with draft, exactly four rows"
        )
        p.reload()
        room(p, key)
        latest(p, "约在下午两点吧")
        assert p.evaluate("document.documentElement.dataset.theme==='dark'")
        assert not errors
        report["page_errors"] = len(errors)
        assert sql(f"SELECT COUNT(*) FROM message_request WHERE from_id='{me}'") == "2"
        check("reload, rotated login and two stored receipts")
        return report
    except Exception as error:  # noqa: BLE001 - scrub diagnostics before reporting
        print(
            "FAIL",
            engine,
            type(error).__name__,
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(error.__traceback__)
                if x.filename.endswith(("mobile.py", "flow.py", "extended.py"))
            ],
            list(report["layouts"].values())[-1:],
            errors,
            flush=True,
        )
        if p.locator("#app").is_visible():
            capture(p, engine + "-failed")
        return None
    finally:
        b.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument(
        "engines", nargs="*", default=["chrome", "msedge", "firefox", "webkit"]
    )
    args = ap.parse_args()
    assert args.engines and set(args.engines) <= {
        "chrome",
        "msedge",
        "firefox",
        "webkit",
    }
    report = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "scope": "simulated layouts, synthetic composition and transport interruptions only",
        "browsers": {},
    }
    with db() as d, Server(d) as s, sync_playwright() as pw:
        flow.url = s.base

        def sql(q):
            return d.sql(q, "chat_demo_test")

        for i, engine in enumerate(args.engines):
            try:
                result = run_case(pw, s, engine, i, sql)
            except Exception as e:  # noqa: BLE001 - sanitize at the lab boundary
                print(
                    "FAIL",
                    engine,
                    type(e).__name__,
                    [
                        f.lineno
                        for f in traceback.extract_tb(e.__traceback__)
                        if f.filename.endswith("mobile.py")
                    ],
                    flush=True,
                )
                result = None
            report["browsers"][engine] = result
            (w / "mobile-results.json").write_text(
                json.dumps(report, indent=2), encoding="utf8"
            )
    if not all(report["browsers"].values()):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
