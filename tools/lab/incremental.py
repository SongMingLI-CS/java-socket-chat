"""Disposable V14 → V18 recovery drill. All lab connections are loopback, all data synthetic."""

import argparse
import asyncio
import hashlib
import json
import re
import secrets
import shutil
import subprocess
import time
import traceback
from pathlib import Path

import aiohttp
from buildchat import a, env, w
from capacity import seed
from isolated import bin as mysql_bin
from isolated import db
from migration_flow import command
from restore import dump, restore
from run_local import Server, jar

OLD_ARTIFACT = "c4a650c2a41ae341c498c23e2afb021dc77fb60f25af02402aecd36d782773c3"
SCHEMA = "after_test"


def passed(label):
    print("PASS", label, flush=True)


def compare(inst, schema):
    # Compare all synthetic application rows, including binary keys, inside the lab only.
    # Do not include either the rows or their digest in the exported report.
    names = inst.sql("SHOW TABLES", schema).splitlines()
    assert len(names) > 10 and all(re.fullmatch("[a-z_]+", name) for name in names)
    metadata = inst.sql(
        "SET SESSION information_schema_stats_expiry=0; "
        "SELECT table_name,COALESCE(auto_increment,0) FROM information_schema.tables "
        "WHERE table_schema=DATABASE() ORDER BY table_name",
        schema,
    )
    rows = {}
    for name in names:
        columns = inst.sql(
            "SELECT column_name FROM information_schema.columns WHERE table_schema=DATABASE() "
            f"AND table_name='{name}' ORDER BY ordinal_position",
            schema,
        ).splitlines()
        assert all(re.fullmatch("[a-z0-9_]+", c) for c in columns)
        # Compare a sorted multiset of complete row digests, independent of physical order.
        cells = ",".join("IFNULL(HEX(CAST(" + c + " AS BINARY)),'-')" for c in columns)
        projection = inst.sql(
            f"SELECT SHA2(CONCAT_WS(':',{cells}),256) FROM {name} ORDER BY 1", schema
        )
        rows[name] = (
            len(projection.splitlines()),
            hashlib.sha256(projection.encode()).digest(),
        )
    return metadata, rows


def capture_journal(d):
    assert d.journal
    filename = d.sql("SHOW MASTER STATUS").split("\t")[0]
    assert re.fullmatch(r"changes\.\d{6}", filename)
    f = (d.directory / filename).resolve()
    assert f.parent == d.directory.resolve() and f.is_file()
    return f


def replay(d, f):
    assert not d.journal and d.sql("SELECT @@log_bin") == "0"
    result = subprocess.run(
        [
            str(mysql_bin / "mysqlbinlog.exe"),
            "--no-defaults",
            "--skip-gtids",
            "--disable-log-bin",
            "--verify-binlog-checksum",
            str(f),
        ],
        env=env,
        cwd=d.directory,
        capture_output=True,
        check=False,
        timeout=40,
    )
    assert result.returncode == 0 and b"BINLOG" in result.stdout
    # A new, independent instance has just restored the exact full snapshot.
    result = subprocess.run(
        d.command("mysql")
        + ["--binary-mode", "--default-character-set=utf8mb4", SCHEMA],
        env={**env, "MYSQL_PWD": d.pw},
        input=result.stdout,
        capture_output=True,
        check=False,
        timeout=90,
        cwd=d.directory,
    )
    if result.returncode:
        errno = re.findall(rb"ERROR (\d+)", result.stderr)
        print("replay failed", errno[:1], flush=True)
        raise AssertionError("local replay")


class Peer:
    def __init__(self, s, user):
        self.server = s
        self.user = user
        self.notifications = []

    async def open(self, pool):
        self.ws = await pool.ws_connect(
            f"ws://127.0.0.1:{self.server.ws}/", origin=self.server.base.rstrip("/")
        )

    async def ask(self, kind, payload=None, *, key=None, to=None, error=None):
        key = key or secrets.token_hex(13)
        content = payload if isinstance(payload, str) else json.dumps(payload or {})
        await self.ws.send_json(
            {"type": kind, "clientMsgId": key, "content": content, "receiverId": to}
        )
        for _ in range(60):
            frame = await self.ws.receive_json(timeout=8)
            if frame["type"] in {
                "STATUS_NOTIFY",
                "GROUP_CHANGED",
                "FRIEND_UPDATE",
                "GROUP_CHAT",
                "PRIVATE_CHAT",
            }:
                self.notifications.append(frame["type"])
                continue
            assert frame.get("clientMsgId") == key
            body = json.loads(frame["content"])
            if error:
                assert body["code"] == error and not body.get("success")
            else:
                assert body.get("success") and frame["type"] != "ERROR"
            return body
        raise AssertionError("missing response")

    async def login(self, pw):
        result = await self.ask(
            "LOGIN_REQ",
            {"username": self.user, "password": pw, "rememberRequested": False},
        )
        assert result["qqId"] == self.user

    async def change(self, action, version, key, error=None):
        return await self.ask(
            "GROUP_CHANGE_REQ",
            {
                "groupId": "1",
                "revision": str(version),
                "action": action,
                "qqId": "load050",
            },
            key=key,
            error=error,
        )


async def exercise(s, sql, password):
    owner = Peer(s, "load000")
    guest = Peer(s, "load050")
    history = {"peerId": "1", "group": True, "limit": 10}
    g = {"groupId": "1"}
    async with aiohttp.ClientSession(trust_env=False) as pool:
        await owner.open(pool)
        await guest.open(pool)
        await guest.change("leave", 0, "anonymous", "UNAUTHENTICATED")
        await owner.login(password)
        await guest.login(password)
        await guest.ask("CHAT_HISTORY_REQ", history, error="FORBIDDEN")
        await owner.change("invite", 2**63, "revision", "INVALID_REQUEST")
        await owner.change("invite", 0, "nonfriend", "FRIEND_REQUIRED")
        await owner.ask(
            "PRIVATE_CHAT",
            "尚未成为好友",
            key="nofriend",
            to=guest.user,
            error="FRIEND_REQUIRED",
        )
        assert sql("SELECT COUNT(*) FROM group_changes") == "0"
        sql(
            "INSERT INTO friends(user_id,friend_id) VALUES('load000','load050'),('load050','load000')"
        )
        direct = await owner.ask(
            "PRIVATE_CHAT", "升级后的私信 🌱", key="direct", to=guest.user
        )
        assert direct["msgId"] == 100001
        await owner.ask("GROUP_CHAT", "早于邀请", key="before", to="1")
        for table in ("group_changes", "group_members"):
            sql(
                f"CREATE TRIGGER fail_member BEFORE INSERT ON {table} FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='lab failure'"
            )
            try:
                await owner.change("invite", 0, "invitation", "SERVICE_UNAVAILABLE")
                assert sql("SELECT COUNT(*) FROM group_changes") == "0"
                assert sql("SELECT COUNT(*) FROM group_members") == "50"
            finally:
                sql("DROP TRIGGER fail_member")
        passed(
            "anonymous, invalid version, nonfriend and two transactional failure cases"
        )
        first = await owner.change("invite", 0, "invitation")
        assert not first["replayed"]
        repeat = await owner.change("invite", 0, "invitation")
        assert repeat["replayed"] and repeat["revision"] == first["revision"]
        await owner.change("remove", 0, "stale", "CONFLICT")
        await owner.change("remove", first["revision"], "invitation", "CONFLICT")
        assert not (
            await guest.ask(
                "GROUP_CHANGE_REQ", {"action": "status", "requestKey": "invitation"}
            )
        )["found"]
        assert not (await guest.ask("CHAT_HISTORY_REQ", history))["messages"]
        old = await guest.ask("GROUP_CHAT", "第一次进群", key="old-window", to="1")
        await guest.ask("MSG_READ_REQ", {**history, "lastMsgId": old["msgId"]})
        await guest.ask("CONV_UPDATE_REQ", {**history, "action": "pin"})
        sql(
            "CREATE TRIGGER fail_remove BEFORE DELETE ON group_members FOR EACH ROW "
            "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='lab failure'"
        )

        def check_edges(count):
            for table, column in (
                ("group_members", "qq_id"),
                ("group_read", "qq_id"),
                ("conversation_pref", "user_id"),
            ):
                assert sql(
                    f"SELECT COUNT(*) FROM {table} WHERE {column}='load050'"
                ) == str(count)

        try:
            await owner.change(
                "remove", first["revision"], "remove", "SERVICE_UNAVAILABLE"
            )
            check_edges(1)
            assert sql("SELECT COUNT(*) FROM group_changes") == "1"
        finally:
            sql("DROP TRIGGER fail_remove")
        second = await owner.change("remove", first["revision"], "remove")
        check_edges(0)
        await guest.ask("GROUP_MEMBERS_REQ", g, error="FORBIDDEN")
        await owner.ask("GROUP_CHAT", "离开期间", key="between", to="1")
        third = await owner.change("invite", second["revision"], "again")
        assert not (await guest.ask("CHAT_HISTORY_REQ", history))["messages"]
        await guest.ask(
            "MSG_STATUS_REQ", {"clientMsgId": "old-window"}, error="FORBIDDEN"
        )
        await guest.ask(
            "MSG_READ_REQ", {**history, "lastMsgId": old["msgId"]}, error="FORBIDDEN"
        )
        await guest.ask(
            "GROUP_CHAT", "第一次进群", key="old-window", to="1", error="FORBIDDEN"
        )
        assert (await guest.ask("GROUP_MEMBERS_REQ", g))["membershipId"] == third[
            "revision"
        ]
        current = await owner.ask("GROUP_CHAT", "重新入群后可见", key="visible", to="1")
        await guest.ask("MSG_READ_REQ", {**history, "lastMsgId": current["msgId"]})
        await guest.ask("CONV_UPDATE_REQ", {**history, "action": "mute"})
        await owner.ask("FRIEND_REMOVE_REQ", {"qqId": "load050"})
        await owner.ask(
            "PRIVATE_CHAT",
            "已不再是好友",
            key="denied",
            to=guest.user,
            error="FRIEND_REQUIRED",
        )
        assert (await owner.ask("MSG_STATUS_REQ", {"clientMsgId": "direct"}))["found"]
        assert (await guest.ask("CHAT_HISTORY_REQ", history))["messages"][0][
            "msgId"
        ] == current["msgId"]
        assert guest.notifications.count("GROUP_CHAT") == 1
        assert guest.notifications.count("GROUP_CHANGED") == 3
        await guest.ws.close()
        await owner.ws.close()
        passed(
            "replay, conflicts, remove rollback, window reset and post-removal history rules"
        )
        return {
            "group_revision": third["revision"],
            "visible_id": current["msgId"],
            "direct_id": direct["msgId"],
        }


async def verify_protocol(server, pw, facts):
    async with aiohttp.ClientSession(trust_env=False) as pool:
        owner, guest = Peer(server, "load000"), Peer(server, "load050")
        for peer in (owner, guest):
            await peer.open(pool)
            await peer.login(pw)
        found = await owner.ask(
            "GROUP_CHANGE_REQ", {"action": "status", "requestKey": "again"}
        )
        assert found["found"] and found["revision"] == facts["group_revision"]
        await owner.ask(
            "PRIVATE_CHAT",
            "已不再是好友",
            key="denied",
            to=guest.user,
            error="FRIEND_REQUIRED",
        )
        assert (await owner.ask("MSG_STATUS_REQ", {"clientMsgId": "direct"}))[
            "message"
        ]["msgId"] == facts["direct_id"]
        assert (
            await owner.ask(
                "PRIVATE_CHAT", "升级后的私信 🌱", key="direct", to=guest.user
            )
        )["replayed"]
        await guest.ask(
            "MSG_STATUS_REQ", {"clientMsgId": "old-window"}, error="FORBIDDEN"
        )
        response = await guest.ask(
            "CHAT_HISTORY_REQ", {"peerId": "1", "group": True, "afterMsgId": 0}
        )
        assert [r["msgId"] for r in response["messages"]] == [facts["visible_id"]]
        conv = await guest.ask("CONVERSATION_LIST_REQ")
        summary = next(r for r in conv["conversations"] if r["group"])
        assert (
            summary["muted"]
            and summary["unread"] == 0
            and summary["membershipId"] == facts["group_revision"]
        )
        await guest.ws.close()
        await owner.ws.close()
        passed(
            "replayed service preserves author receipts, relationship policy, read position and group window"
        )


def setup(d, previous):
    if previous:
        assert (
            previous.name == jar.name
            and hashlib.sha256(previous.read_bytes()).hexdigest() == OLD_ARTIFACT
        )
        old = w / "previous.jar"
        shutil.copyfile(previous, old)
        assert hashlib.sha256(old.read_bytes()).hexdigest() == OLD_ARTIFACT
        assert command(Server(d, appjar=old), ["--migrate"], True)
        return old
    d.sql(
        "CREATE TABLE schema_version (version INT NOT NULL PRIMARY KEY,description VARCHAR(255),"
        "checksum VARCHAR(64),applied_at DATETIME DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB",
        "chat_demo_test",
    )
    for i in [1, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14]:
        script = next(
            (a / "src/main/resources/db/migration").glob(f"V{i}__*.sql")
        ).read_text(encoding="utf8")
        digest = hashlib.sha256(script.encode()).hexdigest()
        d.sql(
            script
            + f"\nINSERT INTO schema_version(version,description,checksum) VALUES({i},'fixture','{digest}');",
            "chat_demo_test",
        )
    return None


def drill(before, out):
    password = secrets.token_hex(18)
    with db(journal=True) as d:

        def sql(q):
            return d.sql(q, SCHEMA)

        out["mysql"] = d.sql("SELECT VERSION()")
        assert (
            d.sql("SELECT @@log_bin,@@binlog_format,@@binlog_row_image")
            == "1\tROW\tFULL"
        )
        previous = setup(d, before)
        seed(lambda q: d.sql(q, "chat_demo_test"), password)
        legacy = dump(d, "chat_demo_test")
        prior = compare(d, "chat_demo_test")
        restore(d, SCHEMA, legacy)
        assert prior == compare(d, SCHEMA)
        out.update(
            previous_jar_verified=bool(previous),
            old_rows=100000,
            previous_backup_bytes=len(legacy),
        )
        passed("V14 full restore with 100000 rows and matching sequences")
        app = Server(d, more=d.config(SCHEMA))
        assert command(app, ["--verify-db"], False, "pending migration")
        start = time.monotonic()
        assert command(app, ["--migrate"], True)
        out["upgrade_millis"] = round((time.monotonic() - start) * 1000)
        assert command(app, ["--verify-db"], True)
        assert (
            sql(
                "SELECT COUNT(*) FROM group_members WHERE membership_id=0 AND visible_after_msg_id=0"
            )
            == "50"
        )
        assert sql("SELECT MAX(version) FROM schema_version") == "18"
        # Simulate a crash after ALTER and before the durable version stamp.
        sql("DELETE FROM schema_version WHERE version>=16")
        assert command(app, ["--migrate"], True)
        assert sql("SELECT COUNT(*) FROM schema_version WHERE version>=16") == "3"
        out["alter_restart"] = True
        passed("V18 migration and interrupted ALTER recovery")
        full = dump(d, SCHEMA)
        baseline = compare(d, SCHEMA)
        d.sql("FLUSH BINARY LOGS")
        journal = capture_journal(d)
        with Server(
            d,
            more={
                **d.config(SCHEMA),
                "CHAT_DB_VERIFYONLY": "true",
                "CHAT_MAINTENANCE_ARCHIVEENABLED": "true",
                "CHAT_MAINTENANCE_ARCHIVEINTERVALSECONDS": "5",
                "CHAT_MAINTENANCE_ARCHIVEBATCHLIMIT": "500",
            },
        ) as s:
            facts = asyncio.run(exercise(s, sql, password))
            deadline = time.monotonic() + 18
            while (
                int(sql("SELECT COUNT(*) FROM messages_archive")) == 20000
                and time.monotonic() < deadline
            ):
                time.sleep(0.2)
        assert s.p.returncode == 0
        assert capture_journal(d) == journal
        d.sql("FLUSH BINARY LOGS")
        assert command(app, ["--verify-db"], True)
        if previous:
            # This JAR understands only V14. It must refuse rather than weaken the new permissions.
            check_old = Server(d, appjar=previous, more=d.config(SCHEMA))
            assert command(
                check_old,
                ["--verify-db"],
                False,
                "unknown or noncontiguous migration history",
            )
            out["downgrade_blocked"] = True
        expected = compare(d, SCHEMA)
        final = expected[1]
        cold = final["messages_archive"][0]
        assert cold > 20000 and cold + final["messages"][0] == 100005
        assert final["message_request"][0] == 5 and final["group_changes"][0] == 3
        assert sql("SELECT COUNT(*) FROM users WHERE status<>0") == "0"
        out.update(
            snapshot_bytes=len(full),
            binlog_bytes=journal.stat().st_size,
            archived=cold - 20000,
            tables={name: v[0] for name, v in final.items()},
            facts=facts,
        )
        passed("post-cutover archive and full source audit")
        with db() as target:
            start = time.monotonic()
            restore(target, SCHEMA, full)
            out["base_restore_millis"] = round((time.monotonic() - start) * 1000)
            assert baseline == compare(target, SCHEMA)
            assert baseline != expected
            start = time.monotonic()
            replay(target, journal)
            out["incremental_millis"] = round((time.monotonic() - start) * 1000)
            actual = compare(target, SCHEMA)
            if actual != expected:
                print(
                    "mismatches",
                    [n for n in final if actual[1][n] != final[n]],
                    "sequence mismatch",
                    actual[0] != expected[0],
                )
                raise AssertionError("delta mismatch")
            assert command(
                Server(target, more=target.config(SCHEMA)), ["--verify-db"], True
            )
            passed(
                "second isolated instance matches all table row multisets and AUTO_INCREMENT after binlog replay"
            )
            with Server(
                target, more={**target.config(SCHEMA), "CHAT_DB_VERIFYONLY": "true"}
            ) as t:
                asyncio.run(verify_protocol(t, password, facts))
            assert t.p.returncode == 0
            out["independent_restore_and_protocol_check"] = True
        assert not target.directory.exists()
        restore(d, "recovered_test", dump(d, SCHEMA))
        assert compare(d, "recovered_test") == expected
        restore(d, "rollback_test", legacy)
        assert compare(d, "rollback_test") == prior
        if previous:
            assert command(
                Server(d, appjar=previous, more=d.config("rollback_test")),
                ["--verify-db"],
                True,
            )
        assert (
            d.sql("SELECT COUNT(*) FROM messages WHERE msg_id>100000", "rollback_test")
            == "0"
        )
        assert sql("SELECT COUNT(*) FROM messages WHERE msg_id>100000") == "5"
        passed(
            "V14 rollback copy lacks new writes, V18 source and independent full restore preserve them"
        )
        out["separate_full_restore_and_legacy_rollback"] = True
        # Probe repair gates only on the disposable third copy.
        test = Server(d, more=d.config("recovered_test"))
        mutations = [
            (
                "UPDATE group_members SET visible_after_msg_id=0 WHERE qq_id='load050'",
                "inconsistent membership window",
                "UPDATE group_members SET visible_after_msg_id=100004 WHERE qq_id='load050'",
            ),
            (
                "UPDATE group_changes SET prior_revision=0 WHERE action='remove'",
                "invalid membership receipt",
                "UPDATE group_changes SET prior_revision=(SELECT change_id FROM (SELECT MIN(change_id) change_id FROM group_changes) q) WHERE action='remove'",
            ),
            (
                "UPDATE group_read SET last_msg_id=100003 WHERE qq_id='load050'",
                "read position predates membership",
                "UPDATE group_read SET last_msg_id=100005 WHERE qq_id='load050'",
            ),
        ]
        for bad, reason, repair in mutations:
            d.sql(bad, "recovered_test")
            assert command(test, ["--verify-db"], False, reason)
            d.sql(repair, "recovered_test")
            assert command(test, ["--verify-db"], True)
        assert compare(d, "recovered_test") == expected
        out["corruption_controls"] = len(mutations)
        passed("three data drift controls stop audit, repairs restore equality")
    assert not d.directory.exists()
    out["ephemeral_directories_removed"] = True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument(
        "--previous",
        type=Path,
        help="optional exact 1.4.0 release JAR, checked before execution",
    )
    args = ap.parse_args()
    out = {
        "passed": False,
        "artifact_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
    }
    if not (mysql_bin / "mysqlbinlog.exe").is_file():
        raise SystemExit("mysqlbinlog.exe required for the isolated recovery drill.")
    try:
        drill(args.previous, out)
        out["passed"] = True
    except Exception as exc:  # noqa: BLE001 - sanitize at the lab boundary
        print(
            "FAIL",
            type(exc).__name__,
            str(exc) if str(exc).startswith("isolated SQL error ") else "",
            [
                (Path(x.filename).name, x.name, x.lineno)
                for x in traceback.extract_tb(exc.__traceback__)
                if x.filename.endswith(
                    (
                        "incremental.py",
                        "restore.py",
                        "migration_flow.py",
                        "capacity.py",
                        "isolated.py",
                    )
                )
            ],
            flush=True,
        )
        raise SystemExit(1)
    finally:
        (w / "incremental-results.json").write_text(
            json.dumps(out, indent=2), encoding="utf8"
        )


if __name__ == "__main__":
    main()
