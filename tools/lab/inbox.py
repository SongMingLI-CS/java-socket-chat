"""Check a high-history inbox against a separate, row-by-row Python oracle."""

import asyncio
import hashlib
import json
import secrets
import subprocess
import time
import traceback
from collections import defaultdict

import aiohttp
from buildchat import w
from capacity import distribution, name
from isolated import db
from rejoin import Session
from run_local import Server, jar

REPEATS = 6
FIX = "chat_demo_test"
ME = name(0)


def private_rows(sql, password):
    value = hashlib.sha256(password.encode()).hexdigest()
    sql(
        "INSERT INTO users(qq_id,nickname,password) VALUES "
        + ",".join(f"('{name(i)}','测试{i}','{value}')" for i in range(133))
    )
    sql(
        "INSERT INTO friends(user_id,friend_id) VALUES "
        + ",".join(f"('{ME}','{name(i)}'),('{name(i)}','{ME}')" for i in range(1, 129))
    )
    sql(f"""INSERT INTO conversation_pref(user_id,is_group,peer_id,muted,hidden,pinned) VALUES
      ('{ME}',0,'{name(5)}',1,0,0),('{ME}',0,'{name(9)}',0,1,0),('{ME}',0,'{name(11)}',0,0,1);
    CREATE TABLE digit (n INT PRIMARY KEY);
    INSERT INTO digit VALUES(0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
    CREATE TEMPORARY TABLE seq(n INT PRIMARY KEY);
    INSERT INTO seq SELECT a.n+10*b.n+100*c.n+1000*d.n+10000*e.n FROM digit a
        CROSS JOIN digit b CROSS JOIN digit c CROSS JOIN digit d CROSS JOIN digit e;
    DROP TABLE digit;
    INSERT INTO messages(msg_id,from_id,to_id,content,msg_type,send_time,is_read)
    SELECT n+1,IF(mine,'{ME}',peer),IF(mine,peer,'{ME}'),CONCAT('私聊 ',n+1),'PRIVATE_CHAT',
      NOW()-INTERVAL 2 DAY,IF(mine OR MOD(n,7)=0,1,0)
      FROM (SELECT n,MOD(n DIV 132,3)=0 AS mine,CONCAT('load',LPAD(MOD(n,132)+1,3,'0')) AS peer
        FROM seq WHERE n<80000) parts ORDER BY n;
    INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id<=40000;
    DELETE FROM messages WHERE msg_id<=40000;""")
    rows = defaultdict(list)
    for n in range(80000):
        peer = n % 132 + 1
        mine = (n // 132) % 3 == 0
        rows[False, peer].append((n + 1, mine, not mine and n % 7 != 0))
    return rows


def add_groups(sql, rows, first, last):
    # Each fixed group has 50 original members. Groups and history are added between windows.
    for i in range(first, last + 1):
        start = 80000 + (i - 1) * 625
        cmd = f"INSERT INTO chat_groups(group_id,name,owner_id) VALUES ({i},'讨论组{i}','{name(1)}');"
        cmd += (
            "INSERT INTO group_members(group_id,qq_id) VALUES "
            + ",".join(f"({i},'{name(k)}')" for k in range(50))
            + ";"
        )
        cmd += (
            "INSERT INTO messages(msg_id,from_id,to_id,content,msg_type,send_time,is_read) VALUES "
            + ",".join(
                f"({start + j},'{name(j % 50)}','{i}','群聊 {start + j}','GROUP_CHAT',NOW()-INTERVAL 1 DAY,0)"
                for j in range(1, 626)
            )
            + ";"
        )
        cmd += f"INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id BETWEEN {start + 1} AND {start + 175};"
        cmd += (
            f"DELETE FROM messages WHERE msg_id BETWEEN {start + 1} AND {start + 175};"
        )
        read = 0 if i % 2 else 400
        if read:
            cmd += f"INSERT INTO group_read(group_id,qq_id,last_msg_id) VALUES({i},'{ME}',{start + read});"
        if i in (5, 9, 11):
            cmd += f"INSERT INTO conversation_pref(user_id,is_group,peer_id,muted,hidden,pinned) VALUES ('{ME}',1,'{i}',{int(i == 5)},{int(i == 9)},{int(i == 11)});"
        sql(cmd)
        rows[True, i] = [
            (start + n, n % 50 == 0, n % 50 != 0 and n > read) for n in range(1, 626)
        ]
    sql("ANALYZE TABLE messages,messages_archive,group_members")


def oracle(rows):
    expected = {}
    for (group, i), records in rows.items():
        unread = [mid for mid, _, flag in records if flag]
        mid, mine, _ = records[-1]
        expected[group, str(i) if group else name(i)] = {
            "pinned": i == 11,
            "muted": i == 5,
            "hidden": i == 9,
            "lastFromMe": mine,
            "lastMsgId": mid,
            "lastContent": ("群聊 " if group else "私聊 ") + str(mid),
            "unread": len(unread),
            "firstUnreadId": unread[0] if unread else 0,
        }
    return expected


def validate(result, endpoint, expected, n):
    total = sum(
        v["unread"] for v in expected.values() if not v["muted"] and not v["hidden"]
    )
    if endpoint == "GROUP_LIST_REQ":
        assert len(result["groups"]) == n
        assert {v["groupId"] for v in result["groups"]} == set(range(1, n + 1))
        assert all(v["memberCount"] == 50 for v in result["groups"])
    elif endpoint == "FRIEND_LIST_REQ":
        actual = {v["qqId"]: v["unread"] for v in result["friends"]}
        assert len(result["friends"]) == 128 and actual == {
            name(i): expected[False, name(i)]["unread"] for i in range(1, 129)
        }
        assert (
            result["friendsUnreadTotal"] == sum(actual.values())
            and result["unreadTotal"] == total
        )
    else:
        assert result["friendCount"] == 128 and result["unreadTotal"] == total
        visible = [(v["group"], v["peerId"]) for v in result["conversations"]]
        assert visible == sorted(
            (k for k, v in expected.items() if not v["hidden"]),
            key=lambda k: (expected[k]["pinned"], expected[k]["lastMsgId"]),
            reverse=True,
        )
        hidden = {(v["group"], v["peerId"]) for v in result["hidden"]}
        assert hidden == {k for k, v in expected.items() if v["hidden"]} and len(
            hidden
        ) == len(result["hidden"])
        assert all(
            "lastContent" not in v and "unread" not in v for v in result["hidden"]
        )
        for v in result["conversations"]:
            ref = expected[v["group"], v["peerId"]]
            assert all(v[key] == value for key, value in ref.items() if key != "hidden")
    return total


async def run(s, sql, password, rows, info):
    def counts():
        v = s.db.sql("""SELECT COALESCE(SUM(COUNT_STAR),0),COALESCE(SUM(SUM_ROWS_EXAMINED),0)
             FROM performance_schema.events_statements_summary_by_digest
             WHERE SCHEMA_NAME='chat_demo_test' AND (DIGEST_TEXT LIKE 'SELECT %' OR DIGEST_TEXT LIKE 'WITH %')""")
        return [int(x) for x in v.split()]

    async with aiohttp.ClientSession(trust_env=False) as pool:
        c = Session(0, "inbox", info)
        await c.open(pool, s, password)
        try:
            first = 1
            for n in [1, 8, 32]:
                # 1 login + 3 windows x 3 endpoints x (1 warm-up + 6 samples)
                # would send 64 frames against a 60/10s connection budget.
                # Separate 43 and 21 frames without relaxing the limit or retrying.
                if n == 32:
                    assert c.num == 43
                    pause = time.monotonic()
                    await asyncio.sleep(10.25)
                    info["unmeasured_pause_seconds"] = round(
                        time.monotonic() - pause, 3
                    )
                add_groups(sql, rows, first, n)
                first = n + 1
                ref = oracle(rows)
                window = {
                    "groups": n,
                    "private": 132,
                    "friends": 128,
                    "all_rows": sum(map(len, rows.values())),
                    "cold_rows": int(sql("SELECT COUNT(*) FROM messages_archive")),
                    "endpoints": {},
                }
                assert window["cold_rows"] == 40000 + 175 * n
                assert (
                    int(sql("SELECT COUNT(*) FROM messages")) + window["cold_rows"]
                    == window["all_rows"]
                )
                for endpoint, per_request in (
                    ("FRIEND_LIST_REQ", 3),
                    ("GROUP_LIST_REQ", 1),
                    ("CONVERSATION_LIST_REQ", 2),
                ):
                    window["unread_total"] = validate(
                        await c.ask(endpoint), endpoint, ref, n
                    )
                    before = counts()
                    samples = []
                    for _ in range(REPEATS):
                        start = time.perf_counter()
                        try:
                            reply = await c.ask(endpoint)
                        except AssertionError:
                            print("Unexpected response", n, endpoint, c.num, flush=True)
                            raise
                        samples.append(round((time.perf_counter() - start) * 1000, 3))
                        validate(reply, endpoint, ref, n)
                    after = counts()
                    selects = after[0] - before[0]
                    print(n, endpoint, selects, distribution(samples), flush=True)
                    assert selects == per_request * REPEATS
                    window["endpoints"][endpoint] = {
                        "selects": selects,
                        "samples_ms": samples,
                        "ms": distribution(samples),
                        "rows_examined": after[1] - before[1],
                    }
                info["windows"].append(window)
            info["requests_including_login"] = c.num
            assert c.num == 64 and info["unmeasured_pause_seconds"] >= 10
        finally:
            await c.close()


def main():
    info = {
        "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "windows": [],
        "unexpected_disconnects": 0,
        "scope": "single authenticated client, synthetic hot and cold history including legacy unread rows",
    }
    with db() as d:

        def sql(q):
            return d.sql(q, FIX)

        with Server(d) as s:
            password = secrets.token_hex(16)
            rows = private_rows(sql, password)
            asyncio.run(run(s, sql, password, rows, info))
        verify = subprocess.run(
            [*s.cmd(), "--verify-db"],
            env=s.env,
            cwd=w,
            capture_output=True,
            check=False,
            timeout=150,
        )
        assert verify.returncode == 0 and b"SCHEMA_OK" in verify.stdout + verify.stderr
        assert not info["unexpected_disconnects"] and s.p.returncode == 0
        info["audit_passed"] = True
    assert not d.directory.exists()
    (w / "inbox-results.json").write_text(json.dumps(info, indent=2), encoding="utf8")
    print(
        "PASS all hot/cold summaries, order, privacy, unread totals and statement counts",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:  # noqa: BLE001 - disclose only diagnostic locations for synthetic fixtures
        print(
            "FAIL",
            type(exc).__name__,
            str(exc) if str(exc).startswith("isolated SQL error ") else "",
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith(("isolated.py", "inbox.py", "rejoin.py"))
            ],
        )
        raise SystemExit(1)
