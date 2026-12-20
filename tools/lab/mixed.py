"""Local, bounded group and private concurrent test using approved synthetic data only."""

import hashlib
import json
import re
import secrets
import sys
import time
import traceback

import psutil
from buildchat import w
from isolated import db
from playwright.sync_api import sync_playwright
from run_local import Server, jar

SETUP = """async secret=>{
    const {Wire}=await import('/js/model.js');
    const out=window.check={clients:[],drops:0,received:new Map(),sent:[],late:0,round:0};
    out.name=i=>'mix'+String(i).padStart(2,'0');
    for(let index=0;index<12;index++) {
        const client=new Wire((type,msg)=>{
            if(!['GROUP_CHAT','PRIVATE_CHAT'].includes(type))return;
            const entry=out.received.get(msg.clientMsgId);
            if(!entry){out.late++;return;}
            entry.push([index,msg.msgId,performance.now(),msg.content,msg.fromId,msg.toId,type]);
        },()=>out.drops++);
        await client.connect();
        await client.request('LOGIN_REQ',{username:out.name(index),password:secret,rememberRequested:false});
        out.clients.push(client);
    }
    out.initial=await out.clients[10].request('CONVERSATION_LIST_REQ');
    if(out.initial.conversations.length)throw Error('unexpected history');
}"""

RUN = """async ([windowId,rounds,interval])=>{
    const out=window.check,wait=ms=>new Promise(ok=>setTimeout(ok,ms));
    const clients=out.clients;
    const measures=[], lists=[];
    const sendOne=async index=>{
        const key=crypto.randomUUID();
        const group=index<4;
        const type=group?'GROUP_CHAT':'PRIVATE_CHAT';
        const to=group?'1':out.name(index+4);
        const content='回环讨论 '+out.round+' / '+index+' 🌿';
        const peers=group?clients.map((_,i)=>i).filter(i=>i!==index):[index+4];
        const expected=peers.length;
        const start=performance.now();
        const events=[];
        out.received.set(key,events);
        const ack=await clients[index].request(type,content,key,to);
        const confirmed=performance.now();
        if(ack.replayed||!Number.isSafeInteger(ack.msgId)||ack.clientMsgId!==key||ack.peerId!==to||
           ack.group!==group)throw Error('malformed acknowledgment');
        while(events.length<expected && performance.now()-start<5000)await wait(5);
        if(events.length!==expected || new Set(events.map(row=>row[0])).size!==expected ||
          events.some(([recipient,id,,body,author,target,kind])=>!peers.includes(recipient)||
          id!==ack.msgId||body!==content||author!==out.name(index)||target!==to||kind!==type))
          throw Error('delivery set');
        out.sent.push({key,group,index,to,id:ack.msgId,expected,content});
        const times=events.map(event=>event[2]-start);
        measures.push([group?1:0,+(confirmed-start).toFixed(2),+Math.min(...times).toFixed(2),+Math.max(...times).toFixed(2)]);
    };
    const started=performance.now();
    for(let n=0;n<rounds;n++){
        out.round++;
        const start=performance.now();
        const read=async (client,type,body)=>{
            const begin=performance.now();
            const res=await clients[client].request(type,body);
            if(type==='CHAT_HISTORY_REQ' && res.messages.some((m,i,a)=>m.msgType!=='GROUP_CHAT'||
               m.toId!=='1'|| (i&&m.msgId<=a[i-1].msgId)))throw Error('live page');
            lists.push([type,+(performance.now()-begin).toFixed(2)]);
        };
        await Promise.all([...[0,1,2,3,4,5].map(sendOne),
          read(6,'CHAT_HISTORY_REQ',{peerId:'1',group:true,limit:40}),
          read(7,'CONVERSATION_LIST_REQ',{}),read(10,'FRIEND_LIST_REQ',{})]);
        if(out.drops||out.late)throw Error('connection');
        await wait(Math.max(0,interval-(performance.now()-start)));
    }
    return {window:windowId,rounds,elapsed_ms:+(performance.now()-started).toFixed(2),measures,lists};
}"""
CHECK = """async()=>{
    const out=window.check,clients=out.clients;
    const wait=ms=>new Promise(ok=>setTimeout(ok,ms));
    await wait(1200);
    if(out.drops||out.late||out.sent.some(v=>out.received.get(v.key).length!==v.expected))throw Error('late delivery');
    const ordered=out.sent.filter(v=>v.group).sort((a,b)=>a.id-b.id);
    const pages=async (client,peerId,group,wanted)=>{
        let afterMsgId=0,more=true,i=0,pages=0;
        while(more) {
            const reply=await clients[client].request('CHAT_HISTORY_REQ',{peerId,group,afterMsgId,limit:100});
            pages++;
            for(const m of reply.messages) {
                const item=wanted[i++];
                if(!item||item.id!==m.msgId||m.content!==item.content||m.clientMsgId!==item.key||
                   m.fromId!==out.name(item.index)||m.toId!==item.to||m.msgId<=afterMsgId)throw Error('history mismatch');
                afterMsgId=m.msgId;
            }
            more=reply.hasMore;
            if(more && (!reply.messages.length||pages>100))throw Error('cursor');
        }
        if(i!==wanted.length)throw Error('history missing');
        return pages;
    };
    const count=await pages(11,'1',true,ordered);
    for(let i=4;i<=5;i++)await pages(i+4,out.name(i),false,out.sent.filter(v=>v.index===i).sort((a,b)=>a.id-b.id));
    const conversation=async index=>(await clients[index].request('CONVERSATION_LIST_REQ')).conversations.find(v=>v.group&&v.peerId==='1');
    const first=await conversation(11);
    if(first.unread!==ordered.length||first.firstUnreadId!==ordered[0].id)throw Error('initial unread');
    const last=ordered.at(-1).id;
    await clients[11].request('MSG_READ_REQ',{peerId:'1',group:true,lastMsgId:last});
    await clients[11].request('MSG_READ_REQ',{peerId:'1',group:true,lastMsgId:ordered[2].id});
    if((await conversation(11)).unread!==0||(await conversation(10)).unread!==ordered.length)throw Error('read position');
    for(const item of [ordered[0],ordered.at(-1),out.sent.find(v=>!v.group)]){
        const ack=await clients[item.index].request(item.group?'GROUP_CHAT':'PRIVATE_CHAT',item.content,item.key,item.to);
        if(!ack.replayed||ack.msgId!==item.id)throw Error('idempotency');
    }
    await wait(1000);
    if(out.drops||out.late||out.sent.some(v=>out.received.get(v.key).length!==v.expected))throw Error('duplicate');
    const unique=new Set(out.sent.map(v=>v.id)).size;
    if(unique!==out.sent.length)throw Error('id mismatch');
    clients.forEach(c=>c.close());
    return {submitted:out.sent.length,distinct_saved_ids:unique,group_history:ordered.length,group_history_pages:count,
       private_history:out.sent.length-ordered.length,correct_recipient_events:[...out.received.values()].reduce((a,v)=>a+v.length,0),
       unexpected_disconnects:out.drops,old_read_ignored:true,other_reader_unaffected:true,confirmed_replays:3,unexpected_delivery:out.late};
}"""


def main():
    start = time.monotonic()
    info = {
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "scope": "one browser, separate Wire instances, loopback, disposable MySQL, default limits, periodic samples at one second, not DOM latency",
        "utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "windows": [],
    }
    with (
        db() as d,
        Server(
            d,
            more={
                "CHAT_SERVER_SAMPLESECONDS": "1",
                "CHAT_SERVER_SOCKET_ENABLED": "false",
            },
        ) as s,
        sync_playwright() as pw,
    ):

        def sql(q):
            return d.sql(q, "chat_demo_test")

        info["db"] = sql("SELECT VERSION(),@@transaction_isolation")
        secret = secrets.token_hex(16)
        initial = hashlib.sha256(secret.encode("ascii")).hexdigest()
        ids = [f"mix{i:02}" for i in range(12)]
        sql(
            "INSERT INTO users(qq_id,nickname,password) VALUES "
            + ",".join(f"('{k}','{k}','{initial}')" for k in ids)
        )
        sql(
            "INSERT INTO chat_groups(name,owner_id) VALUES('并行讨论','mix00');INSERT INTO group_members(group_id,qq_id) VALUES "
            + ",".join(f"(1,'{k}')" for k in ids)
        )
        sql(
            "INSERT INTO friends(user_id,friend_id) VALUES('mix04','mix08'),('mix08','mix04'),('mix05','mix09'),('mix09','mix05')"
        )
        jvm = psutil.Process(s.p.pid)
        b = pw.chromium.launch(
            headless=True,
            channel="chrome",
            args=["--disable-background-networking", "--no-first-run"],
        )
        try:
            info["browser"] = b.version
            page = b.new_page()
            page.goto(s.base)
            page.evaluate(SETUP, secret)
            del secret, initial
            for index in range(4):
                warm = index == 0
                row = page.evaluate(RUN, [index, 8 if warm else 32, 650])
                row["warmup"] = warm
                row["jvm_rss_end_bytes"] = jvm.memory_info().rss
                row["jvm_threads_end"] = jvm.num_threads()
                info["windows"].append(row)
                print("window", index, row["rounds"], row["elapsed_ms"], flush=True)
            totals = info["totals"] = page.evaluate(CHECK)
            assert (
                totals["submitted"] == (8 + 32 * 3) * 6
                and totals["correct_recipient_events"] == (8 + 32 * 3) * 46
            )
            assert sql("SELECT COUNT(*) FROM messages") == str(totals["submitted"])
            assert sql("SELECT COUNT(*) FROM message_request") == str(
                totals["submitted"]
            )
            assert sql("SELECT COUNT(*) FROM messages_archive") == "0"
            assert sql(
                "SELECT COUNT(*) FROM message_request r JOIN messages m ON m.msg_id=r.msg_id AND m.from_id=r.from_id AND m.to_id=r.to_id AND m.msg_type=r.msg_type AND CAST(m.client_msg_id AS BINARY)=r.client_key"
            ) == str(totals["submitted"])
            totals["database_receipts_matched"] = totals["submitted"]
            for _ in range(50):
                if sql("SELECT COUNT(*) FROM users WHERE status<>0") == "0":
                    break
                time.sleep(0.1)
            else:
                raise AssertionError("presence")
            time.sleep(2.4)
        finally:
            b.close()
    samples = []
    for line in s.log.read_text(encoding="utf8", errors="ignore").splitlines():
        match = re.search(
            r"\] (TRAFFIC|DRAINING|STOPPED|STOP_UNRESOLVED|DRAIN_TIMEOUT) ", line
        )
        if match:
            samples.append(
                {
                    "stage": match.group(1),
                    **{k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", line)},
                }
            )
    assert samples and len(samples) >= 60 and samples[-1]["stage"] == "STOPPED"
    assert all(
        samples[-1][k] == 0
        for k in [
            "ws",
            "handlers",
            "online",
            "keys",
            "dbLeased",
            "dbWaiting",
            "queuedBytes",
            "dbFailures",
            "outboundRejected",
            "discarded",
        ]
    )
    assert all(i["stage"] not in ("STOP_UNRESOLVED", "DRAIN_TIMEOUT") for i in samples)
    assert s.p.returncode == 0 and not d.directory.exists()
    info.update(
        traffic=samples,
        db_directory_cleaned=True,
        exit=s.p.returncode,
        elapsed_seconds=round(time.monotonic() - start, 2),
    )
    (w / "mixed-results.json").write_text(
        json.dumps(info, indent=2) + "\n", encoding="utf8"
    )
    print("PASS", info["totals"], len(samples))


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # noqa: BLE001 - sanitize at the lab boundary
        print(
            type(e).__name__,
            [
                x.lineno
                for x in traceback.extract_tb(e.__traceback__)
                if x.filename.endswith("mixed.py")
            ],
        )
        print(
            [
                v
                for v in [
                    "unexpected history",
                    "delivery set",
                    "live page",
                    "connection",
                    "late delivery",
                    "history mismatch",
                    "read position",
                    "duplicate",
                    "idempotency",
                    "cursor",
                    "history missing",
                    "initial unread",
                    "malformed acknowledgment",
                    "id mismatch",
                    "频繁",
                    "未收到",
                    "断开",
                ]
                if v in str(e)
            ]
        )
        sys.exit(1)
