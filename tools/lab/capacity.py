"""One real JVM + real disposable MySQL + 200 in-process WebSocket clients, loopback only."""

import argparse
import asyncio
import collections
import hashlib
import itertools
import json
import math
import platform
import re
import secrets
import shutil
import subprocess
import time
import traceback

import aiohttp
import psutil
from buildchat import w
from isolated import db
from run_local import Server, jar

now = time.perf_counter
SIZE = 200
GROUP = 50
SEED = 100_000


def name(i):
    return f"load{i:03}"


def seed(sql, password):
    initial = hashlib.sha256(password.encode("ascii")).hexdigest()
    sql(
        "INSERT INTO users(qq_id,nickname,password) VALUES "
        + ",".join(f"('{name(i)}','观察{i}','{initial}')" for i in range(SIZE))
    )
    sql(
        "INSERT INTO friends(user_id,friend_id) VALUES "
        + ",".join(f"('{name(i)}','{name(i ^ 1)}')" for i in range(SIZE))
    )
    sql(
        "INSERT INTO chat_groups(name,owner_id) VALUES ('课程讨论','load000');"
        "INSERT INTO group_members(group_id,qq_id) VALUES "
        + ",".join(f"(1,'{name(i)}')" for i in range(GROUP))
    )
    sql("""CREATE TABLE digit (n INT PRIMARY KEY);
        INSERT INTO digit VALUES(0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
        CREATE TEMPORARY TABLE seq(n INT PRIMARY KEY);
        INSERT INTO seq SELECT a.n+b.n*10+c.n*100+d.n*1000+e.n*10000 FROM digit a
            CROSS JOIN digit b CROSS JOIN digit c CROSS JOIN digit d CROSS JOIN digit e;
        DROP TABLE digit;
        INSERT INTO messages(msg_id,from_id,to_id,content,msg_type,send_time,is_read)
        SELECT n+1,CONCAT('load',LPAD(IF(n<90000,n%200,n%50),3,'0')),
          IF(n<90000,CONCAT('load',LPAD((n%200)^1,3,'0')),'1'),CONCAT('历史样本 ',n+1,' 🐾'),
          IF(n<90000,'PRIVATE_CHAT','GROUP_CHAT'),
          IF(n<27000,NOW()-INTERVAL 45 DAY,NOW()-INTERVAL 1 DAY), IF(n<90000,1,0)
          FROM seq ORDER BY n;
        INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id<=20000;
        DELETE FROM messages WHERE msg_id<=20000;
        INSERT INTO group_read(group_id,qq_id,last_msg_id) SELECT 1,qq_id,100000 FROM group_members;
        ANALYZE TABLE messages,messages_archive,group_members;""")
    assert sql("SELECT COUNT(*) FROM messages") == "80000"
    assert sql("SELECT COUNT(*) FROM messages_archive") == "20000"


def distribution(values):
    values = sorted(values)
    assert values

    def pick(p):
        return round(values[math.ceil(len(values) * p) - 1], 3)

    return {
        "n": len(values),
        "p50": pick(0.50),
        "p95": pick(0.95),
        "p99": pick(0.99),
        "max": pick(1),
    }


class Client:
    def __init__(self, lab, index):
        self.lab = lab
        self.index = index
        self.pending = {}
        self.seq = 0
        self.closing = False

    async def open(self, pool, server, password):
        self.ws = await pool.ws_connect(
            f"ws://127.0.0.1:{server.ws}/", origin=server.base.rstrip("/")
        )
        self.reader = asyncio.create_task(self.receive())
        r = await self.call(
            "LOGIN_REQ",
            {
                "username": name(self.index),
                "password": password,
                "rememberRequested": False,
            },
        )
        assert r["qqId"] == name(self.index)

    async def receive(self):
        try:
            async for item in self.ws:
                if item.type != aiohttp.WSMsgType.TEXT:
                    raise AssertionError("non-text frame")
                frame = json.loads(item.data)
                key = frame.get("clientMsgId")
                kind = frame["type"]
                if kind in {"PRIVATE_CHAT", "GROUP_CHAT"}:
                    self.lab.arrive(self.index, frame)
                elif key in self.pending:
                    fut = self.pending[key]
                    if not fut.done():
                        fut.set_result(frame)
                    else:
                        self.lab.errors["duplicate reply"] += 1
                elif kind != "STATUS_NOTIFY":
                    self.lab.errors["unexpected " + kind] += 1
        except Exception as exc:  # noqa: BLE001 - sanitize at the lab boundary
            self.lab.errors["reader " + type(exc).__name__] += 1
        finally:
            if not self.closing:
                self.lab.errors["disconnect"] += 1
            for f in list(self.pending.values()):
                if not f.done():
                    f.set_exception(ConnectionError())

    async def call(self, kind, data=None, key=None, peer=None):
        self.seq += 1
        key = key or f"q{self.index}-{self.seq}"
        future = self.pending[key] = asyncio.get_running_loop().create_future()
        start = now()
        self.lab.out["attempts"][kind] += 1
        try:
            await self.ws.send_json(
                {
                    "type": kind,
                    "clientMsgId": key,
                    "receiverId": peer,
                    "content": data
                    if isinstance(data, str)
                    else json.dumps(data or {}),
                }
            )
            frame = await asyncio.wait_for(future, 12)
            body = json.loads(frame["content"])
            if frame["type"] == "ERROR" or body.get("success") is False:
                self.lab.errors[kind + " " + body.get("code", "unknown")] += 1
                raise RuntimeError(kind)
            expected = (
                "MSG_ACK"
                if kind.endswith("_CHAT")
                else kind.removesuffix("_REQ") + "_RESP"
            )
            assert frame["type"] == expected
            self.lab.stats[kind].append((now() - start) * 1000)
            return body
        except asyncio.TimeoutError:
            self.lab.errors["timeout " + kind] += 1
            raise
        finally:
            self.pending.pop(key, None)

    async def close(self):
        self.closing = True
        await self.ws.close()
        await self.reader


class Lab:
    def __init__(self, server, args, output):
        self.s = server
        self.args = args
        self.out = output
        self.stats = collections.defaultdict(list)
        self.errors = collections.Counter()
        self.clients = [Client(self, i) for i in range(SIZE)]
        self.inflight = {}
        self.accepted = {}
        self.delivered = 0
        self.row = 0
        self.resources = []
        self.jvm = psutil.Process(server.p.pid)
        # Windows may run a monitor and a separate mysqld worker.
        # Restrict metrics to this private instance and its own descendants.
        root = psutil.Process(server.db.proc.pid)
        self.mysql = [root] + [
            child
            for child in root.children(recursive=True)
            if child.name().lower() == root.name().lower()
        ]
        self.out["mysql_processes"] = len(self.mysql)
        self.out["mysql_scope"] = (
            "sum of isolated mysqld processes including monitor; shared pages can count twice"
        )
        self.out["intervals"] = []
        self.out["attempts"] = collections.Counter()

    def sample(self, phase):
        row = {"second": round(now() - self.start, 2), "phase": phase}
        for label, processes in (("java", [self.jvm]), ("mysql", self.mysql)):
            row[label + "_rss"] = sum(p.memory_info().rss for p in processes)
            row[label + "_threads"] = sum(p.num_threads() for p in processes)
            row[label + "_cpu_seconds"] = round(
                sum(sum(p.cpu_times()[:2]) for p in processes), 2
            )
        self.resources.append(row)

    def arrive(self, recipient, frame):
        item = self.inflight.get(frame["clientMsgId"])
        if item is None or recipient not in item["unseen"]:
            self.errors["duplicate, late or wrong recipient"] += 1
            return
        assert (
            frame["type"],
            frame["senderId"],
            frame["receiverId"],
            frame["content"],
        ) == item["expected"]
        if not item["ids"]:
            self.stats["first_" + frame["type"]].append(1000 * (now() - item["start"]))
        item["unseen"].remove(recipient)
        item["ids"].add(frame["msgId"])
        self.delivered += 1
        if not item["unseen"]:
            self.stats["last_" + frame["type"]].append(1000 * (now() - item["start"]))
            item["done"].set()

    async def send(self, index, group):
        self.row += 1
        key = f"live-{self.row}"
        peers = set(range(GROUP)) - {index} if group else {index ^ 1}
        target = "1" if group else name(index ^ 1)
        kind = "GROUP_CHAT" if group else "PRIVATE_CHAT"
        body = "课程讨论 " + key + " 🌿"
        item = self.inflight[key] = {
            "start": now(),
            "ids": set(),
            "unseen": peers,
            "expected": (kind, name(index), target, body),
            "done": asyncio.Event(),
        }
        ack = await self.clients[index].call(kind, body, key, target)
        await asyncio.wait_for(item["done"].wait(), 12)
        assert (
            item["ids"] == {ack["msgId"]}
            and ack["clientMsgId"] == key
            and not ack["replayed"]
        )
        assert ack["msgId"] > SEED and ack["msgId"] not in self.accepted
        self.accepted[ack["msgId"]] = (key, name(index), target, kind, body)
        del self.inflight[key]
        if group:
            await self.clients[(index + 1) % GROUP].call(
                "MSG_READ_REQ",
                {"peerId": "1", "group": True, "lastMsgId": ack["msgId"]},
            )

    async def inspect(self, index, group):
        c = self.clients[index]
        peer = "1" if group else name(index ^ 1)
        data = await c.call(
            "CHAT_HISTORY_REQ", {"group": group, "peerId": peer, "limit": 30}
        )
        rows = data["messages"]
        assert len(rows) == 30 and len({m["msgId"] for m in rows}) == 30
        assert all(a["msgId"] < b["msgId"] for a, b in itertools.pairwise(rows))
        for m in rows:
            if group:
                assert m["msgType"] == "GROUP_CHAT" and m["toId"] == "1"
            else:
                assert m["msgType"] == "PRIVATE_CHAT" and {m["fromId"], m["toId"]} == {
                    name(index),
                    peer,
                }

    async def refresh(self, i):
        c = self.clients[i]
        pong = await c.call("HEARTBEAT")
        assert pong["online"] and pong["onlineCount"] == SIZE
        result = await c.call("CONVERSATION_LIST_REQ")
        assert {(v["peerId"], v["group"]) for v in result["conversations"]} == (
            {(name(i ^ 1), False)} | ({("1", True)} if i < GROUP else set())
        )
        assert (
            sum(v["unread"] for v in result["conversations"]) == result["unreadTotal"]
        )
        assert len((await c.call("GROUP_LIST_REQ"))["groups"]) == int(i < GROUP)

    async def tick(self, k):
        base = k * 8 % SIZE
        work = [self.refresh((base + j) % SIZE) for j in range(8)]
        work += [self.send((base + j * 2) % SIZE, False) for j in range(4)]
        if k % 2 == 0:
            work.append(self.send(k // 2 % GROUP, True))
        work += [
            self.inspect(k % GROUP, True),
            self.inspect((k + 60) % SIZE, False),
            self.clients[(base + 25) % SIZE].call("FRIEND_LIST_REQ"),
        ]
        if k % 60 == 29:
            work += [
                self.clients[i].call("CONVERSATION_LIST_REQ") for i in range(GROUP)
            ]
        await asyncio.gather(*work)
        if self.errors:
            raise AssertionError("traffic errors")

    async def run(self, password):
        self.start = now()
        self.sample("initial")
        async with aiohttp.ClientSession(
            connector=aiohttp.TCPConnector(limit=SIZE + 10), trust_env=False
        ) as pool:
            try:
                for j in range(0, SIZE, 4):
                    if not self.args.fast and j and j % 52 == 0:
                        await asyncio.sleep(max(0, self.start + (j // 52) * 62 - now()))
                    await asyncio.gather(
                        *(
                            x.open(pool, self.s, password)
                            for x in self.clients[j : j + 4]
                        )
                    )
                    if j % 40 == 0:
                        self.sample("admit")
                        print("admitted", j + 4, flush=True)
                self.out["login_elapsed_s"] = round(now() - self.start, 2)
                assert (await self.clients[0].call("HEARTBEAT"))["onlineCount"] == SIZE
                self.sample("full")
                start = now()
                sample_start = start
                offsets = {key: len(values) for key, values in self.stats.items()}
                print("all online, starting sustained traffic", flush=True)
                for k in range(self.args.seconds):
                    stamp = now()
                    self.stats["lag_ms"].append(max(0, 1000 * (stamp - start - k)))
                    await self.tick(k)
                    self.stats["tick_ms"].append((now() - stamp) * 1000)
                    if k % 10 == 0:
                        self.sample("steady")
                    if (k + 1) % 60 == 0 or k + 1 == self.args.seconds:
                        end = now()
                        self.out["intervals"].append(
                            {
                                "through_tick": k + 1,
                                "at_s": round(end - start, 3),
                                "window_s": round(end - sample_start, 3),
                                "submitted": len(self.accepted),
                                "delivered": self.delivered,
                                "latency_ms": {
                                    key: distribution(values[offsets.get(key, 0) :])
                                    for key, values in self.stats.items()
                                    if len(values) > offsets.get(key, 0)
                                },
                            }
                        )
                        offsets = {
                            key: len(values) for key, values in self.stats.items()
                        }
                        sample_start = end
                        print(
                            "elapsed",
                            k + 1,
                            "submitted",
                            len(self.accepted),
                            "received",
                            self.delivered,
                            flush=True,
                        )
                    await asyncio.sleep(max(0, start + k + 1 - now()))
                self.out["sustained_s"] = round(now() - start, 2)
                self.out["steady_completed"] = {
                    kind: len(self.stats[kind]) - (1 if kind == "HEARTBEAT" else 0)
                    for kind in self.out["attempts"]
                    if kind != "LOGIN_REQ"
                }
                self.out["steady_completed"]["writes"] = len(self.accepted)
                self.out["steady_completed"]["pushes"] = self.delivered
                recovery_start = now()
                # Verify all committed group IDs by paginating through the same server.
                cursor = SEED
                group_ids = []
                while True:
                    reply = await self.clients[49].call(
                        "CHAT_HISTORY_REQ",
                        {
                            "peerId": "1",
                            "group": True,
                            "afterMsgId": cursor,
                            "limit": 100,
                        },
                    )
                    for m in reply["messages"]:
                        assert m["msgId"] > cursor
                        cursor = m["msgId"]
                        group_ids.append(cursor)
                    if not reply["hasMore"]:
                        break
                    await asyncio.sleep(0.25)
                assert group_ids == sorted(
                    i for i, v in self.accepted.items() if v[3] == "GROUP_CHAT"
                )
                self.out["recovered_group_ids"] = len(group_ids)
                self.out["group_replay_s"] = round(now() - recovery_start, 3)
                assert self.delivered == 4 * self.args.seconds + 49 * len(group_ids)
                assert not self.inflight and not self.errors
                self.sample("cooldown")
                await asyncio.sleep(4)
                assert (await self.clients[199].call("HEARTBEAT"))[
                    "onlineCount"
                ] == SIZE
                self.out["observed_online"] = SIZE
                self.sample("idle")
            finally:
                self.out["latency_ms"] = {
                    k: distribution(v) for k, v in self.stats.items() if v
                }
                self.out["snapshots"] = self.resources
                self.out["submitted"] = len(self.accepted)
                self.out["delivered"] = self.delivered
                await asyncio.gather(
                    *(c.close() for c in self.clients if hasattr(c, "ws")),
                    return_exceptions=True,
                )
                self.out["errors"] = dict(self.errors)
        assert not self.errors
        for kind, count in self.out["attempts"].items():
            assert count == len(self.stats[kind])
        assert self.out["steady_completed"]["HEARTBEAT"] == self.args.seconds * 8
        assert self.out["steady_completed"]["CHAT_HISTORY_REQ"] == self.args.seconds * 2

    def verify(self, sql):
        rows = sql(
            "SELECT msg_id,client_msg_id,from_id,to_id,msg_type,content FROM messages "
            "WHERE msg_id>100000 ORDER BY msg_id"
        ).splitlines()
        actual = {
            int(row[0]): tuple(row[1:]) for row in (line.split("\t") for line in rows)
        }
        assert actual == self.accepted
        assert int(sql("SELECT COUNT(*) FROM message_request")) == len(actual)
        hot = int(sql("SELECT COUNT(*) FROM messages"))
        cold = int(sql("SELECT COUNT(*) FROM messages_archive"))
        assert hot + cold == SEED + len(actual)
        assert (
            sql(
                "SELECT COUNT(*) FROM messages_archive WHERE is_read<>1 OR msg_type<>'PRIVATE_CHAT'"
            )
            == "0"
        )
        self.out["stale_online_rows"] = int(
            sql("SELECT COUNT(*) FROM users WHERE status<>0")
        )
        self.out.update(
            hot_final=hot,
            cold_final=cold,
            all_writes_match=True,
            all_offline=self.out["stale_online_rows"] == 0,
        )
        traffic = []
        moves = []
        for line in self.s.log.read_text(
            encoding="utf8", errors="replace"
        ).splitlines():
            fields = {
                key: int(value) for key, value in re.findall(r"(\w+)=(\d+)", line)
            }
            if "ARCHIVE " in line:
                assert "failed" not in fields
                moves.append(fields)
            for event in ("TRAFFIC", "DRAINING", "STOPPED"):
                if event + " " in line and "queuedBytes" in fields:
                    traffic.append({"event": event, **fields})
        self.out["samples"] = traffic
        self.out["archives"] = moves
        assert sum(m["moved"] for m in moves) == cold - 20000
        if self.args.archive:
            expected_rounds = max(
                0, math.floor((self.args.seconds - 2) / self.args.archive)
            )
            assert len(moves) >= min(2, expected_rounds)
            # The fixture has exactly 7,000 old and eligible rows and a fixed 500-row batch.
            assert cold == 20000 + min(7000, 500 * len(moves))
        else:
            assert not moves and cold == 20000
        assert traffic and traffic[-1]["event"] == "STOPPED"
        if "heapUsed" in traffic[-1]:
            self.out["heap_peak_sample_bytes"] = max(t["heapUsed"] for t in traffic)
            self.out["heap_limit_bytes"] = traffic[-1]["heapLimit"]
        # The frozen 1.4 reference emitted no presence backlog or JVM heap
        # fields. Keep the missing observation explicit. Both builds must
        # still prove zero online rows directly in MySQL after shutdown.
        reference = (
            self.out["java_jar_sha256"]
            == "c4a650c2a41ae341c498c23e2afb021dc77fb60f25af02402aecd36d782773c3"
        )
        self.out["pending_presence_observed"] = "pendingPresence" in traffic[-1]
        assert (
            reference
            or self.out["pending_presence_observed"]
            and "heapUsed" in traffic[-1]
        )
        if self.out["pending_presence_observed"]:
            assert traffic[-1]["pendingPresence"] == 0
            assert traffic[-1]["wsCapacityRejected"] == 0
        assert all(
            traffic[-1][k] == 0
            for k in (
                "queuedBytes",
                "dbFailures",
                "outboundRejected",
                "discarded",
                "handlers",
                "online",
                "ws",
                "wsPending",
                "keys",
                "dbLeased",
                "dbWaiting",
            )
        )
        steady = [v for v in traffic if v["online"] == SIZE]
        assert steady and any(v["queuedBytes"] == 0 for v in steady)
        self.out["peak"] = {
            k: max(v[k] for v in traffic)
            for k in (
                "queuedBytes",
                "oldestMs",
                "dbWaiting",
                "dbLeased",
                "handlers",
                "online",
            )
        }
        self.out["unarchived_eligible"] = int(
            sql(
                "SELECT COUNT(*) FROM messages WHERE msg_type='PRIVATE_CHAT' AND is_read=1 "
                "AND send_time<NOW()-INTERVAL 30 DAY"
            )
        )
        assert self.out["unarchived_eligible"] == 27000 - cold
        assert (
            self.resources[-1]["mysql_cpu_seconds"]
            > self.resources[0]["mysql_cpu_seconds"]
        )
        self.out["peaks_rss"] = {
            k: max(v[k] for v in self.resources) for k in ("java_rss", "mysql_rss")
        }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seconds", type=int, default=900)
    ap.add_argument("--archive", type=int, default=0, help="0 off; 5..86400 seconds")
    ap.add_argument(
        "--fast",
        action="store_true",
        help="lab-only 300 login attempts per minute per loopback address",
    )
    args = ap.parse_args()
    assert 10 <= args.seconds <= 14400 and (
        args.archive == 0 or 5 <= args.archive <= 86400
    )
    frozen = w / jar.name
    shutil.copyfile(jar, frozen)
    out = {
        "args": vars(args),
        "connections": SIZE,
        "group_members": GROUP,
        "initial_rows": SEED,
        "initial_cold": 20000,
        "initial_eligible": 7000,
        "java_jar_sha256": hashlib.sha256(frozen.read_bytes()).hexdigest(),
        "python": platform.python_version(),
        "aiohttp": aiohttp.__version__,
        "platform": platform.system(),
        "logical_cores": psutil.cpu_count(),
        "physical_memory": psutil.virtual_memory().total,
        "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "passed": False,
    }
    try:
        with db() as d:

            def sql(q):
                return d.sql(q, "chat_demo_test")

            out["database"] = sql(
                "SELECT VERSION(),@@transaction_isolation,@@innodb_buffer_pool_size"
            )
            opts = {
                "CHAT_SERVER_SOCKET_ENABLED": "false",
                "CHAT_SERVER_SAMPLESECONDS": "2",
            }
            if args.fast:
                opts["CHAT_SECURITY_SOURCEPERMINUTE"] = "300"
            if args.archive:
                opts.update(
                    CHAT_MAINTENANCE_ARCHIVEENABLED="true",
                    CHAT_MAINTENANCE_ARCHIVEINTERVALSECONDS=str(args.archive),
                    CHAT_MAINTENANCE_ARCHIVEBATCHLIMIT="500",
                )
            # Finish fixture creation before any maintenance timer can run.
            # Otherwise a short archive period can move rows that the fixture
            # itself is about to put in the cold table, skewing batch counts.
            app = Server(d, appjar=frozen, more=opts)
            setup = now()
            initialized = subprocess.run(
                [*app.cmd(), "--migrate"],
                env=app.env,
                cwd=w,
                capture_output=True,
                check=False,
                timeout=120,
            )
            assert (
                initialized.returncode == 0
                and b"SCHEMA_OK" in initialized.stdout + initialized.stderr
            )
            password = secrets.token_hex(16)
            seed(sql, password)
            out["fixture_seconds"] = round(now() - setup, 3)

            def storage():
                return sum(
                    f.stat().st_size for f in (d.data / "chat_demo_test").glob("*.ibd")
                )

            out["before_ibd_bytes"] = storage()
            ready_start = now()
            with app as server:
                out["cold_start_seconds"] = round(now() - ready_start, 3)
                experiment = Lab(server, args, out)
                asyncio.run(experiment.run(password))
                drain_start = now()
            out["stop_s"] = round(now() - drain_start, 3)
            assert server.p.returncode == 0
            out["after_ibd_bytes"] = storage()
            experiment.verify(sql)
            verified = subprocess.run(
                [*server.cmd(), "--verify-db"],
                env=server.env,
                cwd=w,
                capture_output=True,
                check=False,
                timeout=120,
            )
            assert (
                verified.returncode == 0
                and b"SCHEMA_OK" in verified.stdout + verified.stderr
            )
            out["schema_audit"] = True
        assert not d.directory.exists()
        out["temporary_database_removed"] = True
        assert out["stale_online_rows"] == 0
        out["passed"] = True
        print("PASS", out["submitted"], out["delivered"], out["peak"], flush=True)
    except Exception as exc:  # noqa: BLE001 - sanitize at the lab boundary
        print(
            "FAIL",
            type(exc).__name__,
            str(exc) if str(exc).startswith("isolated SQL error ") else "",
            [
                x.lineno
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith("capacity.py")
            ],
            out.get("errors", {}),
            flush=True,
        )
        raise SystemExit(1)
    finally:
        out["ended_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        (w / "capacity.json").write_text(
            json.dumps(out, ensure_ascii=False, indent=2), encoding="utf8"
        )


if __name__ == "__main__":
    main()
