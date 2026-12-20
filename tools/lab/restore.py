"""In-memory logical backups and fresh restores. This fixture never opens an existing database."""

import hashlib
import json
import subprocess as sp
import sys
import traceback

from buildchat import a, env, w
from isolated import bin as mysql_bin
from isolated import db
from migration_flow import check, command, record
from run_local import Server


def dump(d, schema):
    assert schema in {"chat_demo_test", "after_test"}
    result = sp.run(
        [
            arg
            for arg in d.command("mysqldump")
            if not arg.startswith("--connect-timeout=")
        ]
        + [
            "--single-transaction",
            "--quick",
            "--no-tablespaces",
            "--set-gtid-purged=OFF",
            "--skip-add-drop-table",
            "--skip-add-locks",
            "--skip-dump-date",
            "--default-character-set=utf8mb4",
            "--hex-blob",
            schema,
        ],
        cwd=d.directory,
        env={**env, "MYSQL_PWD": d.pw},
        capture_output=True,
        timeout=40,
    )
    if result.returncode != 0 or b"CREATE TABLE" not in result.stdout:
        import re

        print(
            "dump unavailable",
            result.returncode,
            re.findall(
                r"(?:Error |error: |errno: |Got error: )(\d+)",
                result.stderr.decode("utf8", "ignore"),
            ),
            flush=True,
        )
        raise RuntimeError("synthetic dump unavailable")
    return result.stdout


def restore(d, target, data):
    assert target in {"after_test", "recovered_test", "rollback_test"}
    d.sql(f"CREATE DATABASE {target} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
    assert not d.sql("SHOW TABLES", target)
    completed = sp.run(
        d.command("mysql")
        + ["--binary-mode", "--default-character-set=utf8mb4", target],
        cwd=d.directory,
        env={**env, "MYSQL_PWD": d.pw},
        input=data,
        capture_output=True,
        timeout=40,
    )
    if completed.returncode != 0:
        raise RuntimeError("could not load into a new test database")


def equivalent(d, first, second):
    queries = [
        "SELECT version,checksum FROM schema_version ORDER BY version",
        "SELECT qq_id,nickname FROM users ORDER BY qq_id",
        "SELECT user_id,friend_id FROM friends ORDER BY user_id,friend_id",
        "SELECT group_id,owner_id,name FROM chat_groups ORDER BY group_id",
        "SELECT group_id,qq_id FROM group_members ORDER BY group_id,qq_id",
        "SELECT * FROM messages ORDER BY msg_id",
        "SELECT * FROM messages_archive ORDER BY msg_id",
        "SET SESSION information_schema_stats_expiry=0;SELECT AUTO_INCREMENT FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='messages'",
    ]
    if first == "after_test":
        queries.extend(
            [
                "SELECT from_id,HEX(client_key),msg_id,msg_type,to_id,saved_at,format_version FROM message_request ORDER BY msg_id",
                "SELECT * FROM conversation_pref ORDER BY user_id,is_group,peer_id",
                "SELECT * FROM group_read ORDER BY group_id,qq_id",
                "SELECT owner_id,HEX(request_key),group_id,request_name,invited FROM group_creation ORDER BY group_id",
            ]
        )
    return all(d.sql(query, first) == d.sql(query, second) for query in queries)


def run():
    if not (mysql_bin / "mysqldump.exe").is_file():
        raise SystemExit("mysqldump.exe is required for this isolated drill.")
    with db() as d:

        def seed(q):
            return d.sql(q, "chat_demo_test")

        seed(
            "CREATE TABLE schema_version (version INT NOT NULL PRIMARY KEY,description VARCHAR(255),checksum VARCHAR(64),applied_at DATETIME DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB"
        )
        for i in [1, 5, 6, 7, 8, 9, 10]:
            script = next(
                (a / "src/main/resources/db/migration").glob(f"V{i}__*.sql")
            ).read_text(encoding="utf8")
            digest = hashlib.sha256(script.encode()).hexdigest()
            seed(
                script
                + f"\nINSERT INTO schema_version(version,description,checksum) VALUES({i},'baseline','{digest}');"
            )
        seed("""INSERT INTO users(qq_id,nickname,password) VALUES ('a','甲','disabled'),('b','乙','disabled');
            INSERT INTO friends(user_id,friend_id) VALUES ('a','b'),('b','a');
            INSERT INTO chat_groups(name,owner_id) VALUES('云朵','a');
            INSERT INTO group_members(group_id,qq_id) VALUES(1,'a'),(1,'b');
            INSERT INTO messages(from_id,to_id,content,client_msg_id,msg_type,send_time,is_read)
              VALUES ('a','b','第一条 ↔ 🐱','cold','PRIVATE_CHAT',NOW(),1),
                     ('a','1','第二条','group','GROUP_CHAT',NOW(),0),
                     ('b','a','第三条','warm','PRIVATE_CHAT',NOW(),0);
            INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id=1;
            DELETE FROM messages WHERE msg_id=1;
            INSERT INTO conv_state(user_id,peer_id,pinned,hidden) VALUES('a','b',1,0);
            ALTER TABLE messages AUTO_INCREMENT=321""")
        old = dump(d, "chat_demo_test")
        restore(d, "after_test", old)
        check(
            "V10 fresh restore preserves eight projections including auto increment",
            equivalent(d, "chat_demo_test", "after_test"),
        )
        stage = Server(d, more=d.config("after_test"))
        check("migrate restored V10 to V14", command(stage, ["--migrate"], True))
        check("full audit before new writes", command(stage, ["--verify-db"], True))

        def stage_sql(q):
            return d.sql(q, "after_test")

        check(
            "all old hot, cold and group receipts recovered",
            stage_sql("SELECT COUNT(*) FROM message_request WHERE format_version=0")
            == "3",
        )
        stage_sql("""INSERT INTO group_read(group_id,qq_id,last_msg_id) VALUES (1,'b',2);
            INSERT INTO group_creation(owner_id,request_key,group_id,request_name,invited) VALUES ('a','synthetic',1,'云朵','b');
            START TRANSACTION;
            INSERT INTO messages(from_id,to_id,content,client_msg_id,msg_type,send_time,is_read)
                VALUES ('b','a','升级后的增量','cold','PRIVATE_CHAT',NOW(),0);
            INSERT INTO message_request(from_id,client_key,msg_id,msg_type,to_id,saved_at)
                SELECT from_id,CAST(client_msg_id AS BINARY),msg_id,msg_type,to_id,send_time FROM messages WHERE msg_id=LAST_INSERT_ID();
            COMMIT""")
        check(
            "new sender reuses key independently at reserved position",
            stage_sql("SELECT max(msg_id) FROM messages") == "321"
            and stage_sql(
                "SELECT count(*) FROM message_request WHERE client_key='cold'"
            )
            == "2",
        )
        after = dump(d, "after_test")
        restore(d, "recovered_test", after)
        check(
            "V14 full restore preserves twelve projections",
            equivalent(d, "after_test", "recovered_test"),
        )
        restored = Server(d, more=d.config("recovered_test"))
        check(
            "recovered V14 passes full audit", command(restored, ["--verify-db"], True)
        )
        restore(d, "rollback_test", old)
        check(
            "separate V10 rollback restore preserves original rows",
            equivalent(d, "chat_demo_test", "rollback_test"),
        )
        check(
            "V10 copy lacks the V14 delta; independent upgraded copy still has it",
            d.sql("SELECT COUNT(*) FROM messages WHERE msg_id=321", "rollback_test")
            == "0"
            and d.sql(
                "SELECT count(*) FROM message_request WHERE msg_id=321",
                "recovered_test",
            )
            == "1",
        )
        check(
            "verifyOnly refuses V10 until explicitly migrated",
            command(
                Server(
                    d, more={**d.config("rollback_test"), "CHAT_DB_VERIFYONLY": "true"}
                ),
                [],
                False,
                "check=pending migration",
            ),
        )
    (w / "restore-results.json").write_text(
        json.dumps(record, indent=2), encoding="utf8"
    )


if __name__ == "__main__":
    try:
        run()
    except Exception as e:
        print(
            "FAIL",
            type(e).__name__,
            [
                (x.name, x.lineno)
                for x in traceback.extract_tb(e.__traceback__)
                if x.filename.endswith(
                    ("restore.py", "migration_flow.py", "isolated.py")
                )
            ],
        )
        sys.exit(1)
