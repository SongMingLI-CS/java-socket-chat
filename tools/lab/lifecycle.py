"""Observe a real in-flight message across bounded shutdown, followed by a fresh JVM."""

import json
import re
import secrets
import sys
import time
import traceback
from concurrent.futures import ThreadPoolExecutor

from buildchat import w
from isolated import db
from playwright.sync_api import sync_playwright
from run_local import Server


def metrics(log, kind):
    rows = [x for x in log.splitlines() if "] " + kind + " " in x]
    assert rows, kind
    return {key: int(value) for key, value in re.findall(r"(\w+)=(\d+)", rows[-1])}


def wait_until(predicate, limit=6):
    end = time.monotonic() + limit
    while time.monotonic() < end:
        if predicate():
            return
        time.sleep(0.08)
    raise AssertionError("expected state did not arrive")


def open_pair(page, s, pw, new):
    page.goto(s.base)
    page.evaluate(
        """async ([pw,newUsers])=>{
        const {Wire}=await import('/js/model.js');
        const result=window.result={delivered:[],acks:[],closed:0};
        const clients=window.clients=[];
        for(const name of ['sender','reader']) {
            const wire=new Wire((type,msg)=>{
                if(type==='PRIVATE_CHAT')result.delivered.push(msg.msgId);
            },()=>result.closed++);
            await wire.connect();
            if(newUsers)await wire.request('REGISTER_REQ',{qqId:name,nickname:name,password:pw});
            await wire.request('LOGIN_REQ',{username:name,password:pw,rememberRequested:false});
            clients.push(wire);
        }
    }""",
        [pw, new],
    )


def main():
    report = {}
    with db() as d, sync_playwright() as pw:
        browser = pw.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:

            def sql(q):
                return d.sql(q, "chat_demo_test")

            page = browser.new_page()
            secret = secrets.token_hex(14)
            for i, budget in enumerate([6500, 80]):
                key = "drain-" + str(i)
                s = Server(
                    d,
                    more={
                        "CHAT_SERVER_DRAINMILLIS": str(budget),
                        "CHAT_SERVER_SAMPLESECONDS": "1",
                    },
                )
                with s:
                    open_pair(page, s, secret, i == 0)
                    if i == 0:
                        sql(
                            "INSERT INTO friends(user_id,friend_id) VALUES ('sender','reader'),('reader','sender')"
                        )
                    sql("INSERT IGNORE INTO conversation_guard VALUES ('send:sender')")
                    with ThreadPoolExecutor(max_workers=1) as worker:
                        job = worker.submit(
                            sql,
                            "START TRANSACTION; SELECT conversation_key FROM conversation_guard WHERE conversation_key='send:sender' FOR UPDATE; SELECT GET_LOCK('lab_held',0); DO SLEEP(4); ROLLBACK;",
                        )
                        wait_until(
                            lambda: (
                                sql("SELECT IS_USED_LOCK('lab_held') IS NOT NULL")
                                == "1"
                            )
                        )
                        page.evaluate(
                            """key=>{
                            clients[0].request('PRIVATE_CHAT','停机前的消息',key,'reader')
                            .then(msg=>result.acks.push(msg.msgId)).catch(()=>result.unknown=true)
                        }""",
                            key,
                        )
                        wait_until(
                            lambda: (
                                d.sql(
                                    "SELECT COUNT(*) FROM performance_schema.data_lock_waits"
                                )
                                != "0"
                            )
                        )
                        s.p.stdin.close()
                        s.p.wait(timeout=18)
                        job.result(timeout=5)
                    wait_until(lambda: page.evaluate("result.closed===2"))
                    raw = s.log.read_text(encoding="utf-8", errors="replace")
                    assert (
                        secret not in raw
                        and d.pw not in raw
                        and "停机前的消息" not in raw
                    )
                    assert s.p.returncode == 0
                    before = metrics(raw, "DRAINING")
                    after = metrics(
                        raw,
                        "STOP_UNRESOLVED" if "STOP_UNRESOLVED" in raw else "STOPPED",
                    )
                    states = page.evaluate("result")
                    assert before["handlers"] == 1
                    item = {
                        "budget_ms": budget,
                        "before": before,
                        "after": after,
                        "ack_count": len(states["acks"]),
                        "delivery_count": len(states["delivered"]),
                        "timeout_reported": "DRAIN_TIMEOUT" in raw,
                    }
                    if i == 0:
                        assert not item["timeout_reported"]
                        assert (
                            len(states["acks"]) == 1
                            and states["acks"] == states["delivered"]
                        )
                        assert all(
                            after[k] == 0
                            for k in [
                                "ws",
                                "tcp",
                                "online",
                                "keys",
                                "handlers",
                                "queuedBytes",
                                "dbLeased",
                                "discarded",
                            ]
                        )
                    else:
                        assert item["timeout_reported"]
                    report[key] = item
                    print("PASS", key, "bounded shutdown", item, flush=True)
                with Server(d) as fresh:
                    open_pair(page, fresh, secret, False)
                    check = page.evaluate(
                        """async key=>{
                        const receipt=await clients[0].request('MSG_STATUS_REQ',{clientMsgId:key});
                        const history=await clients[1].request('CHAT_HISTORY_REQ',{peerId:'sender',group:false});
                        const rows=history.messages.filter(m=>m.clientMsgId===key);
                        return [receipt.found,rows.length,rows.length===1&&receipt.message.msgId===rows[0].msgId];
                    }""",
                        key,
                    )
                    dbcount = int(
                        sql(
                            "SELECT COUNT(*) FROM messages WHERE client_msg_id='"
                            + key
                            + "'"
                        )
                    )
                    assert dbcount in [0, 1] and (dbcount == 1 or i == 1)
                    assert check == [bool(dbcount), dbcount, bool(dbcount)]
                    if states["acks"]:
                        assert dbcount == 1
                    item["rows_after_restart"] = dbcount
                    item["receipt_matches_history"] = True
                    print(
                        "PASS", key, "reconciliation after restart", dbcount, flush=True
                    )
            assert not any(d.pw in x for x in [json.dumps(report)])
            (w / "lifecycle-results.json").write_text(
                json.dumps(report, indent=2), encoding="utf8"
            )
        except Exception as e:
            print(
                "FAIL",
                type(e).__name__,
                [
                    x.lineno
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith("lifecycle.py")
                ],
            )
            sys.exit(1)
        finally:
            browser.close()


if __name__ == "__main__":
    main()
