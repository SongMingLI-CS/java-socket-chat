"""Count application SELECTs and time accepted synthetic frames. Never accepts a host or a credential."""

import hashlib
import json
import os
import secrets
import sys
import time

from buildchat import w
from isolated import db
from playwright.sync_api import sync_playwright
from run_local import Server, jar


def main():
    out = {
        "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "scope": "one loopback Java process, disposable MySQL, Chrome; no throughput claim",
        "friends": [],
        "groups": [],
    }
    with db() as d, Server(d) as s, sync_playwright() as pw:

        def sql(query):
            return d.sql(query, "chat_demo_test")

        browser = pw.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:
            page = browser.new_page()
            page.goto(s.base)
            out.update(
                browser=browser.version,
                db=sql("SELECT VERSION(),@@transaction_isolation"),
                cpus=os.cpu_count(),
            )
            password = secrets.token_hex(12)
            initial = hashlib.sha256(password.encode()).hexdigest()
            fixtures = ["test_%03d" % n for n in range(132)]
            sql(
                "INSERT INTO users(qq_id,nickname,password) VALUES "
                + ",".join(f"('{u}','{u}','{initial}')" for u in fixtures)
            )
            sql(
                "INSERT INTO messages(from_id,to_id,content,send_time) VALUES ('test_131','test_000','非好友未读',NOW())"
            )
            page.evaluate(
                """async pw=>{
                const {Wire}=await import('/js/model.js');
                const state=window.bench={sockets:[], arrivals:new Map(), seen:0};
                state.login=async (idx,pw)=>{
                    const id='test_'+String(idx).padStart(3,'0');
                    const wire=new Wire((type,m)=>{
                        if (type!=='GROUP_CHAT')return;
                        const rows=state.arrivals.get(m.clientMsgId);
                        if(rows) rows.push([idx,performance.now(),m.msgId]);
                    },()=>state.closed=(state.closed||0)+1);
                    await wire.connect();
                    await wire.request('LOGIN_REQ',{username:id,password:pw,rememberRequested:false});
                    state.sockets[idx]=wire;
                };
                await state.login(0,pw);
            }""",
                password,
            )

            def counts():
                v = d.sql("""SELECT COALESCE(SUM(COUNT_STAR),0), COALESCE(SUM(SUM_ROWS_EXAMINED),0)
                FROM performance_schema.events_statements_summary_by_digest
                WHERE SCHEMA_NAME='chat_demo_test' AND (DIGEST_TEXT LIKE 'SELECT %' OR DIGEST_TEXT LIKE 'WITH %')""")
                return [int(n) for n in v.split()]

            previous = 0
            for n in (0, 16, 128):
                if n > previous:
                    ids = fixtures[previous + 1 : n + 1]
                    sql(
                        "INSERT INTO friends(user_id,friend_id) VALUES "
                        + ",".join(
                            f"('test_000','{u}'),('{u}','test_000')" for u in ids
                        )
                    )
                    sql(
                        "INSERT INTO messages(from_id,to_id,content,send_time) VALUES "
                        + ",".join(f"('{u}','test_000','未读',NOW())" for u in ids)
                    )
                previous = n
                page.evaluate(
                    "async()=>{await bench.sockets[0].request('FRIEND_LIST_REQ')}"
                )
                before = counts()
                t = page.evaluate(
                    """async n=>{
                    const times=[];
                    for(let i=0;i<9;i++) {
                        const start=performance.now();
                        const res=await bench.sockets[0].request('FRIEND_LIST_REQ');
                        times.push(+(performance.now()-start).toFixed(2));
                        if(res.friends.length!==n||res.friendsUnreadTotal!==n||res.unreadTotal!==n+1||
                             res.friends.some(u=>u.unread!==1)) throw Error('unexpected aggregate');
                    }
                    return times;
                }""",
                    n,
                )
                after = counts()
                item = {
                    "friends": n,
                    "roundtrips_ms": t,
                    "attempts": len(t),
                    "timeouts": 0,
                    "selects_in_window": after[0] - before[0],
                    "rows_examined": after[1] - before[1],
                }
                assert item["selects_in_window"] == 3 * len(t), item[
                    "selects_in_window"
                ]
                out["friends"].append(item)
                print(
                    "PASS friends",
                    n,
                    "SELECTs",
                    item["selects_in_window"],
                    "for",
                    len(t),
                    flush=True,
                )
            # Login and 3 x (one warm-up + nine measured requests) use 31
            # of the default 60 frames in 10 s. Start fan-out in a fresh
            # window. Never raise the limit or retry a rejected send.
            pause = time.monotonic()
            time.sleep(10.25)
            out["unmeasured_pause_seconds"] = round(time.monotonic() - pause, 3)
            sql("INSERT INTO chat_groups(name,owner_id) VALUES ('小组','test_000')")
            sql("INSERT INTO group_members(group_id,qq_id) VALUES(1,'test_000')")
            previous = 0
            for size in (2, 8, 16, 50):
                ids = fixtures[previous + 1 : size + 1]
                sql(
                    "INSERT INTO group_members(group_id,qq_id) VALUES "
                    + ",".join(f"(1,'{u}')" for u in ids)
                )
                page.evaluate(
                    """async ([start,end,pw])=>{
                    for(let i=start;i<=end;i+=2) {
                        const logins = [bench.login(i,pw)];
                        if(i<end)logins.push(bench.login(i+1,pw));
                        await Promise.all(logins);
                    }
                }""",
                    [previous + 1, size, password],
                )
                previous = size
                rounds = page.evaluate(
                    """async size=>{
                  const rows=[],wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));
                  for(let rep=0;rep<3;rep++){
                    const samples=[];
                    for(let n=0;n<6;n++){
                      bench.checkpoint={size,rep,n};
                      const tag=crypto.randomUUID(),peers=[];
                      bench.arrivals.set(tag,peers);
                      const start=performance.now();
                      let ack;
                      try {
                        ack=await bench.sockets[0].request('GROUP_CHAT','群内同步 '+size+' '+rep+' '+n,tag,'1');
                      } catch(e) {
                        bench.checkpoint.code=/^[A-Z_]{1,32}$/.test(e.code) ? e.code : 'UNKNOWN';
                        throw e;
                      }
                      const ackAt=performance.now();
                      while(peers.length<size && performance.now()-start<6000)await wait(3);
                      if(peers.length!==size || new Set(peers.map(v=>v[0])).size!==size ||
                         peers.some(v=>v[2]!==ack.msgId) || bench.closed) throw Error('membership or receipt mismatch');
                      const times=peers.map(v=>v[1]);
                      const elapsed=t=>+(t-start).toFixed(2);
                      samples.push({ack:elapsed(ackAt),first:elapsed(Math.min(...times)),last:elapsed(Math.max(...times))});
                      await wait(210);
                      if(peers.length!==size)throw Error('duplicate delivery');
                      bench.arrivals.delete(tag);
                    }
                    rows.push(samples);
                  }
                  return rows;
                }""",
                    size,
                )
                count = int(
                    sql(
                        "SELECT COUNT(*) FROM messages WHERE msg_type='GROUP_CHAT' AND to_id='1'"
                    )
                )
                assert count == 18 * (len(out["groups"]) + 1)
                out["groups"].append(
                    {
                        "online_recipients": size,
                        "windows_ms": rounds,
                        "attempts": 18,
                        "timeouts": 0,
                        "expected_deliveries": size * 18,
                        "matching_deliveries": size * 18,
                    }
                )
                print(
                    "PASS group", size, "recipients", size * 18, "observed", flush=True
                )
            page.evaluate("bench.sockets.forEach(w=>w.close())")
            for i in range(100):
                if sql("SELECT COUNT(*) FROM users WHERE status<>0") == "0":
                    break
                time.sleep(0.1)
            else:
                raise AssertionError("presence did not converge")
            out["offline_after_close"] = True
        except Exception as e:
            import traceback

            print(
                "FAILED",
                type(e).__name__,
                [
                    x.lineno
                    for x in traceback.extract_tb(e.__traceback__)
                    if x.filename.endswith("scale.py")
                ],
                flush=True,
            )
            if isinstance(e, AssertionError) and str(e).isnumeric():
                print("statement count", str(e))
            if any(
                reason in str(e)
                for reason in (
                    "aggregate",
                    "membership or receipt",
                    "duplicate delivery",
                    "频繁",
                    "未收到",
                    "登录",
                    "断开",
                )
            ):
                print(
                    [
                        reason
                        for reason in (
                            "aggregate",
                            "membership or receipt",
                            "duplicate delivery",
                            "频繁",
                            "未收到",
                            "登录",
                            "断开",
                        )
                        if reason in str(e)
                    ]
                )
            if "page" in locals() and not page.is_closed():
                print(
                    "checkpoint",
                    page.evaluate("()=>window.bench?.checkpoint??null"),
                    flush=True,
                )
            s.show()
            sys.exit(1)
        finally:
            browser.close()
    (w / "scale-results.json").write_text(json.dumps(out, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
