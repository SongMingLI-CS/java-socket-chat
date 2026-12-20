"""Only creates disposable loopback instances under the review workspace."""

import contextlib
import os
import re
import secrets
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import time
from pathlib import Path

from buildchat import build, env, w

bin = Path(
    os.environ.get("CHAT_LAB_MYSQL_BIN", "C:/Program Files/MySQL/MySQL Server 8.0/bin")
).resolve()
if not all((bin / n).is_file() for n in ("mysqld.exe", "mysql.exe", "mysqladmin.exe")):
    raise SystemExit(
        "MySQL 8.0 binaries not found. Set CHAT_LAB_MYSQL_BIN to the bin folder."
    )
_allocated = {3306}


def port():
    while True:
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            n = s.getsockname()[1]
            if n not in _allocated:
                _allocated.add(n)
                return n


def waitport(p, proc, seconds=40):
    for i in range(int(seconds * 10)):
        if proc.poll() is not None:
            raise RuntimeError(
                "Local process stopped before ready: " + str(proc.returncode)
            )
        try:
            with socket.create_connection(("127.0.0.1", p), 0.25):
                return
        except OSError:
            time.sleep(0.1)
    raise RuntimeError("timeout opening test port")


class DB:
    def __init__(self, journal=False):
        self.journal = journal
        self.p = port()
        self.directory = Path(tempfile.mkdtemp(dir=w, prefix="mysql-case-"))
        self.data = self.directory / "data"
        self.pw = secrets.token_hex(24)
        self.proc = None

    def command(self, exe):
        return [
            str(bin / (exe + ".exe")),
            "--no-defaults",
            "--host=127.0.0.1",
            "--protocol=tcp",
            "--port=" + str(self.p),
            "--user=root",
            "--connect-timeout=2",
        ]

    def sql(self, stmt, dbname=None):
        cmd = self.command("mysql") + [
            "-N",
            "--batch",
            "--default-character-set=utf8mb4",
        ]
        if dbname:
            if not re.fullmatch(r"[a-z0-9_]+_test", dbname):
                raise ValueError("test schemas only")
            cmd.append(dbname)
        z = sp.run(
            cmd,
            input=stmt.encode("utf-8"),
            env={**env, "MYSQL_PWD": self.pw},
            stdout=sp.PIPE,
            stderr=sp.PIPE,
            timeout=90,
        )
        if z.returncode:
            number = re.search(rb"ERROR (\d+)", z.stderr)
            label = number.group(1).decode("ascii") if number else "unknown"
            raise RuntimeError("isolated SQL error " + label)
        return z.stdout.decode("utf-8", "replace").strip()

    def start(self):
        base = [
            str(bin / "mysqld.exe"),
            "--no-defaults",
            "--basedir=" + str(bin.parent),
            "--datadir=" + str(self.data),
            "--log-error=" + str(self.directory / "mysqld.log"),
            "--bind-address=127.0.0.1",
            "--mysqlx=OFF",
            *(
                [
                    "--server-id=71",
                    "--log-bin=" + str(self.directory / "changes"),
                    "--binlog-format=ROW",
                    "--binlog-row-image=FULL",
                    "--gtid-mode=OFF",
                ]
                if self.journal
                else ["--skip-log-bin"]
            ),
            "--port=" + str(self.p),
            "--secure-file-priv=NULL",
            "--local-infile=OFF",
            "--pid-file=" + str(self.directory / "mysqld.pid"),
            "--tmpdir=" + str(self.directory),
            "--innodb-buffer-pool-size=64M",
            "--max-connections=70",
        ]
        print("isolated MySQL", self.directory.name, self.p, flush=True)
        sp.run(
            base + ["--initialize-insecure"],
            env=env,
            cwd=self.directory,
            check=True,
            capture_output=True,
            timeout=120,
        )
        init = self.directory / "init.sql"
        init.write_text(
            "ALTER USER 'root'@'localhost' IDENTIFIED BY '"
            + self.pw
            + "';\nCREATE DATABASE chat_system_test CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;\nCREATE DATABASE chat_demo_test CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;\n",
            encoding="ascii",
        )
        try:
            self.proc = sp.Popen(
                base + ["--init-file=" + str(init)],
                cwd=self.directory,
                env=env,
                stdout=sp.DEVNULL,
                stderr=sp.DEVNULL,
                creationflags=sp.CREATE_NO_WINDOW,
            )
            waitport(self.p, self.proc)
            server = self.sql("SELECT @@datadir")
            if (
                Path(server.replace(chr(92) * 2, chr(92))).resolve()
                != self.data.resolve()
            ):
                raise RuntimeError("database path mismatch")
        finally:
            init.unlink(missing_ok=True)
        return self

    def config(self, dbname="chat_demo_test"):
        if not re.fullmatch(r"[a-z0-9_]+_test", dbname):
            raise ValueError("test schemas only")
        return dict(
            CHAT_DB_USER="root",
            CHAT_DB_PASSWORD=self.pw,
            CHAT_DB_URL=f"jdbc:mysql://127.0.0.1:{self.p}/{dbname}?useUnicode=true&characterEncoding=utf8&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&connectTimeout=3000&socketTimeout=10000",
        )

    def close(self):
        if self.proc and self.proc.poll() is None:
            try:
                sp.run(
                    self.command("mysqladmin") + ["shutdown"],
                    env={**env, "MYSQL_PWD": self.pw},
                    capture_output=True,
                    timeout=15,
                )
                self.proc.wait(timeout=12)
            except sp.TimeoutExpired:
                self.proc.terminate()
                self.proc.wait(timeout=15)
        if (
            self.directory.resolve().parent == w.resolve()
            and self.directory.name.startswith("mysql-case-")
        ):
            shutil.rmtree(self.directory)


@contextlib.contextmanager
def db(journal=False):
    inst = DB(journal)
    try:
        yield inst.start()
    finally:
        inst.close()


if __name__ == "__main__":
    with db() as d:
        print("version", d.sql("SELECT VERSION()"), flush=True)
        if "check" not in sys.argv:
            rc = build(
                [
                    *([] if "--fetch" in sys.argv else ["-o"]),
                    "-Dit.db.port=" + str(d.p),
                    "-Dchat.test.wsPort=" + str(port()),
                    "verify",
                ],
                {**d.config("chat_system_test"), "CHAT_RUN_DATABASE_TESTS": "true"},
                "verify",
            )
            sys.exit(rc)
