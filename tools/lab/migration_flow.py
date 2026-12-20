import concurrent.futures as cf
import hashlib
import json
import socket
import subprocess as sp

from buildchat import a, w
from isolated import db
from run_local import Server, ui

record = {}


def check(label, result):
    if not result:
        raise AssertionError(label)
    record[label] = "pass"
    print("PASS", label, flush=True)


def command(s, flags, expect_success, diagnostic=None):
    result = sp.run(s.cmd() + flags, cwd=ui, env=s.env, capture_output=True, timeout=26)
    log = (result.stdout + result.stderr).decode("utf-8", "replace")
    if (
        s.db.pw in log
        or s.env.get("CHAT_DB_PASSWORD", s.db.pw) in log
        or "jdbc:mysql:" in log
    ):
        raise AssertionError("sensitive field leaked")
    if (diagnostic and diagnostic not in log) or expect_success != (
        result.returncode == 0
    ):
        print(
            "Unexpected startup exit",
            result.returncode,
            [
                line.split("START_FAILED")[-1][:115]
                for line in log.splitlines()
                if "START_FAILED" in line
            ],
        )
    if diagnostic and diagnostic not in log:
        raise AssertionError("missing safe diagnostic")
    if expect_success != (result.returncode == 0):
        raise AssertionError(
            "exit "
            + str(result.returncode)
            + " expected success "
            + str(expect_success)
            + " "
            + " ".join(
                line[:135] for line in log.splitlines() if "START_FAILED" in line
            )
        )
    return (
        "SCHEMA_OK" in log
        if expect_success
        else "START_FAILED" in log and "READY schema=" not in log
    )


def main():
    with db() as d:
        s = Server(d)

        def sql(q):
            return d.sql(q, "chat_demo_test")

        check("empty verify-only fails", command(s, ["--verify-db"], False))
        check("no implicit table creation", sql("show tables") == "")
        old = a / "src/main/resources/db/migration"
        try:
            sql((old.parent / "schema.sql").read_text(encoding="utf8"))
        except RuntimeError:
            check(
                "retired schema script fails without creating tables",
                sql("show tables") == "",
            )
        else:
            raise AssertionError("retired schema.sql must fail explicitly")
        s.env["CHAT_DB_VERIFYONLY"] = "tru"
        check(
            "invalid verifyOnly fails before table creation",
            command(s, [], False, "stage=configuration") and sql("show tables") == "",
        )
        s.env.pop("CHAT_DB_VERIFYONLY")
        s.env["CHAT_DB_VERIFYONLY"] = "true"
        check(
            "serve verify-only rejects empty schema",
            command(s, [], False, "stage=schema") and sql("show tables") == "",
        )
        s.env.pop("CHAT_DB_VERIFYONLY")
        sql(
            "CREATE TABLE schema_version (version INT NOT NULL PRIMARY KEY,description VARCHAR(255),checksum VARCHAR(64),applied_at DATETIME DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB;"
        )
        for i in [1, 5, 6, 7, 8, 9, 10]:
            f = next(old.glob("V" + str(i) + "__*.sql"))
            content = f.read_text(encoding="utf-8")
            digest = hashlib.sha256(content.encode()).hexdigest()
            sql(
                content
                + "\nINSERT INTO schema_version(version,description,checksum) VALUES("
                + str(i)
                + ",'baseline','"
                + digest
                + "');"
            )
        sql("""INSERT INTO users(qq_id,nickname,password) VALUES
 ('a','测试甲','disabled'),('b','测试乙','disabled'),('1','数字','disabled');
 INSERT INTO chat_groups (name,owner_id) VALUES('合成群','a');
 INSERT INTO group_members(group_id,qq_id) VALUES(1,'a'),(1,'b');
 INSERT INTO conv_state(user_id,peer_id,pinned,hidden) VALUES('a','1',1,1),('a','b',1,0);
 INSERT INTO messages(from_id,to_id,content,client_msg_id,send_time,is_read)
 VALUES('a','b','甲的测试记录','case-key',NOW(),1),('b','a','乙的测试记录','other',NOW(),0);
 INSERT INTO messages_archive SELECT * FROM messages WHERE msg_id=1;""")
        check(
            "stop on intersecting hot and archive IDs", command(s, ["--migrate"], False)
        )
        check(
            "retains conflicting copies",
            sql(
                "select count(*) from messages m join messages_archive a using (msg_id)"
            )
            == "1",
        )
        sql("update messages_archive set msg_id=88,content='另一条合成消息'")
        check(
            "archive IDs above next allocation require reconciliation",
            command(s, ["--migrate"], False),
        )
        sql("ALTER TABLE messages AUTO_INCREMENT=90")
        check(
            "stop on duplicate historical sender key", command(s, ["--migrate"], False)
        )
        check(
            "unresolved migration not marked",
            sql("select max(version) from schema_version") == "11",
        )
        sql(
            "update messages_archive set msg_id=3,client_msg_id='cold-key'; ALTER TABLE messages AUTO_INCREMENT=4;"
        )
        with cf.ThreadPoolExecutor(max_workers=2) as ex:
            results = list(ex.map(lambda _: command(s, ["--migrate"], True), [0, 1]))
        check("simultaneous migration clients", all(results))
        check(
            "complete v18 manifest",
            sql("select group_concat(version order by version) from schema_version")
            == "1,5,6,7,8,9,10,11,12,13,14,15,16,17,18",
        )
        check(
            "legacy key coverage",
            sql("select count(*) from message_request where format_version=0") == "3",
        )
        check(
            "ambiguous preference stays hidden and unpinned",
            sql(
                "select count(*) from conversation_pref where user_id='a' and peer_id='1' and hidden=1 and pinned=0"
            )
            == "2",
        )
        check(
            "unambiguous pin preserved",
            sql(
                "select count(*) from conversation_pref where user_id='a' and peer_id='b' and pinned=1"
            )
            == "1",
        )
        sql("delete from schema_version where version>=13")
        check(
            "resume after completed ALTER before version stamp",
            command(s, ["--migrate"], True),
        )
        check("repeat no-op schema check", command(s, ["--verify-db"], True))
        sql("ALTER TABLE messages ALTER INDEX idx_inbox INVISIBLE")
        check(
            "invisible hinted index stops service",
            command(s, ["--verify-db"], False, "unusable inbox index: messages"),
        )
        sql("ALTER TABLE messages ALTER INDEX idx_inbox VISIBLE")
        sql(
            "DELETE FROM schema_version WHERE version=18; ALTER TABLE messages_archive DROP INDEX idx_outbox"
        )
        check(
            "incomplete archive ALTER is not stamped",
            command(
                s, ["--migrate"], False, "unexpected index: messages_archive.idx_outbox"
            )
            and sql("SELECT MAX(version) FROM schema_version") == "17",
        )
        sql(
            "ALTER TABLE messages_archive ADD INDEX idx_outbox(msg_type,to_id,from_id,msg_id)"
        )
        check(
            "wrong archive index order is not stamped",
            command(
                s, ["--migrate"], False, "unexpected index: messages_archive.idx_outbox"
            )
            and sql("SELECT MAX(version) FROM schema_version") == "17",
        )
        sql(
            "ALTER TABLE messages_archive DROP INDEX idx_outbox, ADD INDEX idx_outbox(msg_type,from_id,to_id,msg_id)"
        )
        check("resume after verified V18 repair", command(s, ["--migrate"], True))
        check(
            "all version stamps after retry",
            sql("SELECT COUNT(*) FROM schema_version") == "15",
        )
        sql("update message_request set to_id='1' where msg_id=3")
        check(
            "mismatched archived receipt detected",
            command(
                s, ["--verify-db"], False, "message receipt mismatch messages_archive"
            ),
        )
        sql("update message_request set to_id='b' where msg_id=3")
        sql("insert into messages_archive select * from messages where msg_id=1")
        check(
            "restored hot and cold intersection detected",
            command(s, ["--verify-db"], False, "hot and archive overlap"),
        )
        sql("delete from messages_archive where msg_id=1")
        sql(
            "insert into message_request(from_id,client_key,msg_id,msg_type,to_id,saved_at) values('a','synthetic',1001,'PRIVATE_CHAT','b',now())"
        )
        check(
            "orphan receipt detected",
            command(s, ["--verify-db"], False, "orphan message receipt"),
        )
        sql(
            "delete from message_request where msg_id=1001;insert into friends(user_id,friend_id) values('a','b')"
        )
        check(
            "one-way relationship detected",
            command(s, ["--verify-db"], False, "unpaired friend relation"),
        )
        sql(
            "insert into friends(user_id,friend_id) values('b','a');delete from group_members where qq_id='a'"
        )
        check(
            "missing owner membership detected",
            command(s, ["--verify-db"], False, "missing group owner membership"),
        )
        sql("insert into group_members(group_id,qq_id) values(1,'a')")
        sql("INSERT INTO group_read(group_id,qq_id,last_msg_id) VALUES(1,'a',1)")
        check(
            "private position rejected as group read",
            command(s, ["--verify-db"], False, "invalid group read position"),
        )
        sql(
            "UPDATE group_read SET last_msg_id=0; INSERT INTO group_creation(owner_id,request_key,group_id,request_name,invited) VALUES('b','case',1,'fixture','a')"
        )
        check(
            "mismatched group creator rejected",
            command(s, ["--verify-db"], False, "invalid group creation receipt"),
        )
        sql("DELETE FROM group_creation")
        check("audit succeeds after fixture repair", command(s, ["--verify-db"], True))
        sql(
            "INSERT INTO schema_version(version,description,checksum) VALUES(99,'later',repeat('a',64))"
        )
        check("stop on unsupported version", command(s, ["--migrate"], False))
        sql(
            "delete from schema_version where version=99;update schema_version set checksum=null where version=1"
        )
        check("unverified baseline blocked", command(s, ["--migrate"], False))
        sql("update schema_version set checksum=repeat('0',64) where version=1")
        check("checksum drift blocked", command(s, ["--migrate"], False))
        s.env.update(d.config("init_case_test"))
        check("explicit initialization", command(s, ["--init-db"], True))
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", s.tcp))
            busy.listen()
            check("busy native listener does not report ready", command(s, [], False))
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", s.ws))
            busy.listen()
            check("busy WS listener does not report ready", command(s, [], False))
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", s.http))
            busy.listen()
            check(
                "busy HTTP listener does not report ready",
                command(s, [], False, "stage=listeners"),
            )
        for setting, value in [
            ("CHAT_SERVER_HTTP_PORT", str(s.ws)),
            ("CHAT_SERVER_SOCKET_PORT", "0"),
            ("CHAT_SERVER_WS_PORT", "unreadable"),
            ("CHAT_SECURITY_ALLOWEDORIGINS", "*"),
            ("CHAT_SECURITY_TRUSTEDPROXY", "true"),
            ("CHAT_SECURITY_PROXYSECRET", "lab_invalid_value"),
            ("CHAT_MAINTENANCE_ARCHIVEINTERVALSECONDS", "4"),
            ("CHAT_SECURITY_FRIENDSONLY", "typo"),
            ("CHAT_SECURITY_ALLOWEDORIGINS", "https://example.invalid/path"),
        ]:
            not_ready = Server(d, more={setting: value})
            not_ready.env.update(d.config("init_case_test"))
            if setting == "CHAT_SERVER_HTTP_PORT":
                not_ready.env[setting] = str(not_ready.ws)
            check(
                "invalid " + setting + (" path" if "/" in value else ""),
                command(not_ready, [], False, "stage=configuration"),
            )
        for label, extra in [
            (
                "HTTPS refuses legacy contact policy",
                {"CHAT_SECURITY_FRIENDSONLY": "false"},
            ),
            (
                "trusted proxy requires managed credential",
                {
                    "CHAT_SECURITY_TRUSTEDPROXY": "true",
                    "CHAT_SERVER_SOCKET_ENABLED": "false",
                },
            ),
            (
                "trusted proxy requires disabled native socket",
                {
                    "CHAT_SECURITY_TRUSTEDPROXY": "true",
                    "CHAT_SECURITY_PROXYSECRET": "a" * 48,
                },
            ),
        ]:
            config = {
                "CHAT_SECURITY_ALLOWEDORIGINS": "https://example.invalid",
                **extra,
            }
            check(
                label, command(Server(d, more=config), [], False, "stage=configuration")
            )
        d.sql(
            "ALTER TABLE message_request DROP INDEX msg_id, ADD KEY msg_id(msg_id)",
            "init_case_test",
        )
        check("nonunique receipt index blocked", command(s, ["--verify-db"], False))
        d.sql(
            "ALTER TABLE message_request DROP INDEX msg_id, ADD UNIQUE KEY msg_id(msg_id)",
            "init_case_test",
        )
        check("repaired receipt index restored", command(s, ["--verify-db"], True))
        d.sql("alter table friend_requests modify note varchar(19)", "init_case_test")
        check("incompatible column rejected", command(s, ["--verify-db"], False))
        s.env.pop("CHAT_DB_PASSWORD")
        check("missing database secret fails without fallback", command(s, [], False))
    (w / "migration-results.json").write_text(json.dumps(record, indent=2))


if __name__ == "__main__":
    main()
