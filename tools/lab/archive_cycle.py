"""Exercise scheduled archive rollback, retry and changing eligibility in a disposable MySQL instance."""

import hashlib
import json
import re
import subprocess
import time
import traceback

from buildchat import w
from isolated import db
from run_local import Server, jar


def capture(sql):
    row = sql(
        "SELECT COUNT(*),COALESCE(MAX(TIMESTAMPDIFF(SECOND,send_time,NOW())),0),"
        "(SELECT COUNT(*) FROM messages_archive) FROM messages "
        "WHERE is_read=1 AND msg_type='PRIVATE_CHAT' AND send_time<NOW()-INTERVAL 30 DAY"
    )
    count, oldest, cold = map(int, row.split())
    return {"eligible": count, "oldest_seconds": oldest, "cold": cold}


def observe(s, index):
    deadline = time.monotonic() + 18
    while time.monotonic() < deadline:
        events = []
        for line in s.log.read_text(encoding="utf8", errors="ignore").splitlines():
            if "ARCHIVE " in line:
                events.append(
                    {
                        k: int(v)
                        for k, v in re.findall(
                            r"(failed|moved|keepDays|millis)=(\d+)", line
                        )
                    }
                )
        if len(events) > index:
            assert len(events) == index + 1
            return events[index]
        time.sleep(0.10)
    raise AssertionError("scheduled archive event did not arrive")


def experiment(report):
    with db() as d:

        def sql(query):
            return d.sql(query, "chat_demo_test")

        app = Server(
            d,
            more={
                "CHAT_SERVER_SOCKET_ENABLED": "false",
                "CHAT_MAINTENANCE_ARCHIVEENABLED": "true",
                "CHAT_MAINTENANCE_ARCHIVEINTERVALSECONDS": "5",
                "CHAT_MAINTENANCE_ARCHIVEBATCHLIMIT": "3",
                "CHAT_MAINTENANCE_ARCHIVEAFTERDAYS": "30",
            },
        )

        def validate(action):
            proc = subprocess.run(
                [*app.cmd(), action],
                env=app.env,
                cwd=w,
                capture_output=True,
                check=False,
                timeout=90,
            )
            assert proc.returncode == 0 and b"SCHEMA_OK" in proc.stdout + proc.stderr

        validate("--migrate")
        sql(
            "INSERT INTO users(qq_id,nickname,password) VALUES ('alpha','甲','fixture'),('beta','乙','fixture');"
            "INSERT INTO friends(user_id,friend_id) VALUES ('alpha','beta'),('beta','alpha');"
            "INSERT INTO chat_groups(name,owner_id) VALUES ('读书会','alpha');"
            "INSERT INTO group_members(group_id,qq_id) VALUES (1,'alpha'),(1,'beta')"
        )
        # Seven eligible old private messages, six still unread, a recent private
        # message and an old group row. Change eligibility only in this fixture.
        rows = []
        for i in range(1, 16):
            group = i == 15
            kind = "GROUP_CHAT" if group else "PRIVATE_CHAT"
            to = "1" if group else "beta"
            age = 1 if i == 14 else 31 + i
            read = int(i <= 7 or i >= 14)
            rows.append(
                f"({i},'alpha','{to}','记录{i}','{kind}',NOW()-INTERVAL {age} DAY,{read})"
            )
        sql(
            "INSERT INTO messages(msg_id,from_id,to_id,content,msg_type,send_time,is_read) VALUES "
            + ",".join(rows)
        )
        sql(
            "CREATE TRIGGER block_archive_delete BEFORE DELETE ON messages FOR EACH ROW "
            "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='disposable archive rollback'"
        )
        report["initial"] = capture(sql)
        assert report["initial"]["eligible"] == 7
        start = time.monotonic()
        with app as s:
            prior = report["initial"]
            for i, (new, moved) in enumerate(
                [(0, 0), (1, 3), (3, 3), (1, 3), (0, 3), (0, 0)]
            ):
                if i == 1:
                    sql("DROP TRIGGER block_archive_delete")
                if new:
                    sql(
                        f"UPDATE messages SET is_read=1 WHERE is_read=0 AND msg_type='PRIVATE_CHAT' "
                        f"ORDER BY msg_id LIMIT {new}"
                    )
                event = observe(s, i)
                after = capture(sql)
                item = {
                    "cycle": i + 1,
                    "at_s": round(time.monotonic() - start, 2),
                    "became_eligible": new,
                    "event": event,
                    "after": after,
                }
                report["cycles"].append(item)
                if i == 0:
                    assert event == {"failed": 1}
                else:
                    assert event["moved"] == moved and event["keepDays"] == 30
                assert prior["eligible"] + new - moved == after["eligible"]
                assert prior["cold"] + moved == after["cold"]
                assert bool(after["eligible"]) == (after["oldest_seconds"] > 0)
                assert (
                    sql(
                        "SELECT COUNT(*) FROM messages h JOIN messages_archive c USING(msg_id)"
                    )
                    == "0"
                )
                assert sql(
                    "SELECT COUNT(*) FROM messages UNION ALL SELECT COUNT(*) FROM messages_archive"
                ).splitlines() == [str(15 - after["cold"]), str(after["cold"])]
                assert "注册新账号" in s.get().decode("utf8")
                prior = after
        assert app.p.returncode == 0
        assert (
            sql("SELECT GROUP_CONCAT(msg_id ORDER BY msg_id) FROM messages")
            == "13,14,15"
        )
        assert (
            sql(
                "SELECT COUNT(*) FROM messages_archive WHERE content=CONCAT('记录',msg_id) "
                "AND msg_id BETWEEN 1 AND 12 AND is_read=1 AND msg_type='PRIVATE_CHAT'"
            )
            == "12"
        )
        validate("--verify-db")
        report.update(
            remaining_hot=3,
            final_cold=12,
            schema_audit=True,
            protected=["unread", "recent", "group"],
        )
    assert not d.directory.exists()
    report.update(temporary_database_removed=True, passed=True)


def main():
    report = {
        "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "passed": False,
        "interval_s": 5,
        "batch_size": 3,
        "cycles": [],
    }
    try:
        experiment(report)
        print(
            "PASS six archive cycles, atomic failure, restart-free retry, new eligible and untouched messages",
            flush=True,
        )
    except Exception as exc:  # noqa: BLE001 - expose only the case and line
        print(
            "FAIL",
            type(exc).__name__,
            [
                e.lineno
                for e in traceback.extract_tb(exc.__traceback__)
                if e.filename.endswith("archive_cycle.py")
            ],
            flush=True,
        )
        raise SystemExit(1)
    finally:
        (w / "archive-cycle-results.json").write_text(
            json.dumps(report, indent=2), encoding="utf8"
        )


if __name__ == "__main__":
    main()
