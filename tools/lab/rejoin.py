"""Real lost connections, rejoin windows and a hard JVM stop, only on a synthetic local lab."""

import asyncio
import base64
import hashlib
import itertools
import json
import re
import secrets
import sys
import time
import traceback
from contextlib import suppress

import aiohttp
from buildchat import w
from capacity import GROUP, SEED, SIZE, name, now, seed
from isolated import db
from run_local import Server, jar

MODE = {"CHAT_SERVER_SOCKET_ENABLED": "false", "CHAT_SERVER_SAMPLESECONDS": "2"}
TOTAL = 76
LAST = GROUP - 1
MISSING = range(20, GROUP)
REJOIN_AT = 50


class Session:
    def __init__(self, index, phase, report):
        self.i = index
        self.phase = phase
        self.report = report
        self.calls = {}
        self.num = 0
        self.pushes = []
        self.stopping = False

    async def open(self, pool, server, password):
        self.ws = await pool.ws_connect(
            f"ws://127.0.0.1:{server.ws}/", origin=server.base.rstrip("/")
        )
        self.listener = asyncio.create_task(self.read())
        result = await self.ask(
            "LOGIN_REQ",
            {
                "username": name(self.i),
                "password": password,
                "rememberRequested": False,
            },
        )
        assert result["qqId"] == name(self.i)

    async def read(self):
        try:
            async for item in self.ws:
                assert item.type == aiohttp.WSMsgType.TEXT
                frame = json.loads(item.data)
                kind = frame["type"]
                if kind == "GROUP_CHAT":
                    assert frame["receiverId"] == "1"
                    self.pushes.append(
                        (
                            frame["msgId"],
                            frame["clientMsgId"],
                            frame["senderId"],
                            frame["content"],
                        )
                    )
                elif kind not in ("STATUS_NOTIFY", "GROUP_CHANGED"):
                    future = self.calls[frame["clientMsgId"]]
                    future.set_result(frame)
        except (aiohttp.ClientError, ConnectionError):
            if not self.stopping:
                raise
        finally:
            if not self.stopping:
                self.report["unexpected_disconnects"] += 1
            for future in tuple(self.calls.values()):
                if not future.done():
                    future.set_exception(ConnectionError())

    async def ask(self, kind, body=None, key=None, expected_error=None):
        self.num += 1
        key = key or f"rejoin-{self.phase}-{self.i}-{self.num}"
        future = self.calls[key] = asyncio.get_running_loop().create_future()
        try:
            await self.ws.send_json(
                {
                    "clientMsgId": key,
                    "type": kind,
                    "receiverId": "1" if kind == "GROUP_CHAT" else None,
                    "content": body
                    if isinstance(body, str)
                    else json.dumps(body or {}),
                }
            )
            frame = await asyncio.wait_for(future, 12)
            reply = json.loads(frame["content"])
            if expected_error:
                assert reply.get("code") == expected_error and isinstance(
                    reply.get("message", ""), str
                )
                return None
            expected = (
                "MSG_ACK"
                if kind == "GROUP_CHAT"
                else kind.removesuffix("_REQ") + "_RESP"
            )
            assert frame["type"] == expected and reply.get("success", True)
            return reply
        finally:
            del self.calls[key]

    async def close(self):
        self.stopping = True
        await self.ws.close()
        await self.listener


async def many(jobs, step=8):
    todo = iter(jobs)
    while batch := list(itertools.islice(todo, step)):
        await asyncio.gather(*batch)


async def admit(pool, server, password, phase, report):
    clients = [Session(i, phase, report) for i in range(SIZE)]
    start = now()
    try:
        for j in range(0, SIZE, 4):
            if j and j % 52 == 0:
                await asyncio.sleep(max(0, start + 62 * (j // 52) - now()))
            await asyncio.gather(
                *(c.open(pool, server, password) for c in clients[j : j + 4])
            )
        assert (await clients[0].ask("HEARTBEAT"))["onlineCount"] == SIZE
        report["admission_seconds"].append(round(now() - start, 3))
        print("online", phase, SIZE, flush=True)
        return clients, start
    except BaseException:
        await asyncio.gather(
            *(c.close() for c in clients if hasattr(c, "ws")), return_exceptions=True
        )
        raise


async def single_upgrade(server):
    # One transport attempt only. HTTP clients can automatically retry GET
    # after an EOF/reset, counting two actual refusals for a single call.
    host = f"127.0.0.1:{server.ws}"
    nonce = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
    request = (
        f"GET / HTTP/1.1\r\nHost: {host}\r\n"
        "Upgrade: websocket\r\nConnection: Upgrade\r\n"
        f"Origin: {server.base.rstrip('/')}\r\n"
        f"Sec-WebSocket-Key: {nonce}\r\nSec-WebSocket-Version: 13\r\n\r\n"
    )
    reader, writer = await asyncio.open_connection("127.0.0.1", server.ws)
    try:
        try:
            writer.write(request.encode("ascii"))
            await writer.drain()
            assert await reader.read(1) == b"", (
                "unexpected upgrade response at capacity"
            )
        except (ConnectionResetError, ConnectionAbortedError, BrokenPipeError):
            pass
        return "connection closed before upgrade"
    finally:
        writer.close()
        with suppress(ConnectionResetError, ConnectionAbortedError, BrokenPipeError):
            await writer.wait_closed()


async def check_full(server, clients, report):
    # The selected server closes before upgrade in allocateBuffers.
    result = await asyncio.wait_for(single_upgrade(server), 6)
    pongs = await asyncio.gather(
        *(clients[i].ask("HEARTBEAT") for i in (0, GROUP - 1, SIZE - 1))
    )
    assert all(p["online"] and p["onlineCount"] == SIZE for p in pongs)
    # A client-side reset alone does not identify the cause. Correlate
    # with the server's own capacity counter and the full session count.
    for _ in range(40):
        samples = re.findall(
            r"\bws=(\d+) wsPending=(\d+) wsCapacityRejected=(\d+) online=(\d+)\b",
            server.log.read_text(encoding="utf8", errors="replace"),
        )
        if samples and tuple(map(int, samples[-1])) == (SIZE, 0, 1, SIZE):
            break
        await asyncio.sleep(0.2)
    else:
        raise AssertionError("server did not confirm a single capacity refusal")
    report["single_upgrade_attempts"] = 1
    report["pending_after_refusal"] = int(samples[-1][1])
    report["server_capacity_refusals"] = int(samples[-1][2])
    report["over_capacity"] = result
    report["online_after_refusal"] = SIZE


async def read_back(c, wanted):
    visible = wanted[REJOIN_AT:] if c.i == LAST else wanted
    cursor = SEED
    recovered = []
    while True:
        reply = await c.ask(
            "CHAT_HISTORY_REQ",
            {"group": True, "peerId": "1", "afterMsgId": cursor, "limit": 19},
        )
        for m in reply["messages"]:
            assert (
                m["msgId"] > cursor
                and m["msgType"] == "GROUP_CHAT"
                and m["toId"] == "1"
            )
            cursor = m["msgId"]
            recovered.append((cursor, m["clientMsgId"], m["fromId"], m["content"]))
        if not reply["hasMore"]:
            break
        assert reply["messages"]
    assert recovered == visible
    rooms = await c.ask("CONVERSATION_LIST_REQ")
    group = next(v for v in rooms["conversations"] if v["group"] and v["peerId"] == "1")
    unread = [n for n, k, author, body in visible if author != name(c.i)]
    assert group["unread"] == len(unread) and group["firstUnreadId"] == unread[0]
    assert group["lastMsgId"] == visible[-1][0]
    return len(recovered)


async def exercise(s, sql, password, report):
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(limit=230), trust_env=False
    ) as pool:
        users, started = await admit(pool, s, password, "initial", report)
        rows = []
        try:
            await check_full(s, users, report)
            actor = users[0]
            rev = "0"
            for j in range(TOTAL):
                if j == 1:
                    # A sender ACK is not a delivery barrier. First verify every original recipient.
                    for _ in range(160):
                        if all(users[i].pushes for i in range(LAST)):
                            break
                        await asyncio.sleep(0.05)
                    assert all(users[i].pushes == rows for i in range(LAST))
                    assert not users[LAST].pushes
                    report["first_online_deliveries"] = LAST
                    await asyncio.gather(*(users[i].close() for i in MISSING))
                    for _ in range(60):
                        if (await actor.ask("HEARTBEAT"))["onlineCount"] == SIZE - len(
                            MISSING
                        ):
                            break
                        await asyncio.sleep(0.25)
                    else:
                        raise AssertionError("offline users not reclaimed")
                if j in (25, REJOIN_AT):
                    action = "remove" if j == 25 else "invite"
                    answer = await actor.ask(
                        "GROUP_CHANGE_REQ",
                        {
                            "action": action,
                            "groupId": "1",
                            "qqId": name(LAST),
                            "revision": rev,
                        },
                    )
                    assert not answer["replayed"]
                    rev = answer["revision"]
                sender = LAST if j == 0 else j % 10
                body = f"离线期间的群消息 {j} 🌿"
                key = f"recover-msg-{j}"
                ack = await users[sender].ask("GROUP_CHAT", body, key)
                assert (
                    not ack["replayed"]
                    and ack["msgId"] > SEED
                    and (not rows or ack["msgId"] > rows[-1][0])
                )
                rows.append((ack["msgId"], key, name(sender), body))
            assert sql("SELECT COUNT(*) FROM group_changes") == "2"
            assert (
                int(
                    sql(
                        "SELECT visible_after_msg_id FROM group_members WHERE qq_id='load049'"
                    )
                )
                == rows[REJOIN_AT - 1][0]
            )
            print(
                "committed",
                len(rows),
                "offline",
                len(MISSING),
                "membership changes",
                rev,
                flush=True,
            )
            # Wait out the per-source sign-in budget. This run uses no raised limits.
            await asyncio.sleep(max(0, started + 248 - now()))
            for i in MISSING:
                assert users[i].pushes == ([] if i == LAST else rows[:1])
                users[i] = Session(i, "reopen", report)
            tick = now()
            await many((users[i].open(pool, s, password) for i in MISSING), 4)
            for i in range(0, SIZE, 10):
                pongs = await asyncio.gather(
                    *(c.ask("HEARTBEAT") for c in users[i : i + 10])
                )
                assert all(v["onlineCount"] == SIZE for v in pongs)
            for i, u in enumerate(users):
                expected = [v for v in rows if v[2] != name(i)] if i < 20 else []
                assert u.pushes == expected
            report["live_deliveries"] = (
                sum(len(u.pushes) for u in users) + len(MISSING) - 1
            )
            assert report["live_deliveries"] == LAST + (TOTAL - 1) * 19
            await many(read_back(c, rows) for c in users[:GROUP])
            report["catchup_seconds"] = round(now() - tick, 3)
            report["validated_before_crash"] = GROUP
            await users[LAST].ask(
                "MSG_STATUS_REQ",
                {"clientMsgId": rows[0][1]},
                expected_error="FORBIDDEN",
            )
            assert sql("SELECT COUNT(*) FROM users WHERE status<>0") == str(SIZE)
            assert sql("SELECT COUNT(*) FROM message_request") == str(TOTAL)
            # Only the Server object spawned above is terminated. The isolated MySQL remains alive.
            for u in users:
                u.stopping = True
            s.crash()
            await asyncio.wait_for(asyncio.gather(*(u.listener for u in users)), 15)
            assert s.p.returncode != 0
            report["forced_exit"] = s.p.returncode
            report["online_after_crash"] = int(
                sql("SELECT COUNT(*) FROM users WHERE status<>0")
            )
            print(
                "confirmed before crash",
                GROUP,
                "left online in isolated DB",
                report["online_after_crash"],
                flush=True,
            )
        finally:
            await asyncio.gather(*(u.close() for u in users))
        with Server(s.db, more={**MODE, "CHAT_DB_VERIFYONLY": "true"}) as restarted:
            assert sql("SELECT COUNT(*) FROM users WHERE status<>0") == "0"
            report["online_after_restart"] = 0
            new, _ = await admit(pool, restarted, password, "restart", report)
            try:
                await many(read_back(c, rows) for c in new[:GROUP])
                report["validated_after_crash"] = GROUP
                await new[LAST].ask(
                    "MSG_STATUS_REQ",
                    {"clientMsgId": rows[0][1]},
                    expected_error="FORBIDDEN",
                )
                for index in (1, 24, 25, 49, 50, 75):
                    mid, key, author, text = rows[index]
                    c = new[index % 10]
                    assert name(c.i) == author
                    status = await c.ask("MSG_STATUS_REQ", {"clientMsgId": key})
                    assert status["found"] and status["message"]["msgId"] == mid
                    retry = await c.ask("GROUP_CHAT", text, key)
                    assert retry["replayed"] and retry["msgId"] == mid
                await many(u.ask("HEARTBEAT") for u in new)
                assert all(not u.pushes for u in new)
                assert sql("SELECT COUNT(*) FROM message_request") == str(TOTAL)
                assert (
                    int(sql("SELECT COUNT(*) FROM messages WHERE msg_id>100000"))
                    == TOTAL
                )
                assert sql("SELECT COUNT(*) FROM group_members") == "50"
                report.update(
                    committed=TOTAL,
                    prejoin_group_receipt_denied_twice=True,
                    replays_without_fanout=6,
                    rejoin_visible=TOTAL - REJOIN_AT,
                    exact_order_and_recipients=True,
                    recovered_members=len(MISSING),
                )
            finally:
                await asyncio.gather(*(u.close() for u in new))
        assert (
            restarted.p.returncode == 0
            and sql("SELECT COUNT(*) FROM users WHERE status<>0") == "0"
        )
        report["final_online"] = 0


def main():
    report = {
        "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "connections": SIZE,
        "group_size": GROUP,
        "history": SEED,
        "admission_seconds": [],
        "unexpected_disconnects": 0,
        "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }
    with db() as d, Server(d, more=MODE) as s:

        def sql(q):
            return d.sql(q, "chat_demo_test")

        password = secrets.token_hex(16)
        seed(sql, password)
        sql(
            "INSERT INTO friends(user_id,friend_id) VALUES ('load000','load049'),('load049','load000')"
        )
        # The selector handles a pre-upgrade reset synchronously on Windows.
        # The lab has at most 201 sockets and does not use async subprocesses.
        loop = asyncio.SelectorEventLoop()
        try:
            loop.run_until_complete(exercise(s, sql, password, report))
        finally:
            loop.run_until_complete(loop.shutdown_asyncgens())
            loop.run_until_complete(loop.shutdown_default_executor())
            loop.close()
    assert not d.directory.exists() and not report["unexpected_disconnects"]
    report["ended_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    report["ephemeral_database_removed"] = True
    (w / "rejoin-results.json").write_text(
        json.dumps(report, indent=2), encoding="utf8"
    )
    print(
        "PASS all 200 reconnected, 50 authorized histories, old group receipt denied, no second fanout",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:  # noqa: BLE001 - hide protocol and generated credentials
        print(
            "FAIL",
            type(exc).__name__,
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith(
                    ("capacity.py", "isolated.py", "rejoin.py", "run_local.py")
                )
            ],
            flush=True,
        )
        sys.exit(1)
