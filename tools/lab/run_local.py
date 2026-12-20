import re
import subprocess as sp
import time
import urllib.request

from buildchat import a, env, here, java, w
from isolated import port

jar = a / "target/java-socket-chat-jar-with-dependencies.jar"
bundled = here.parent / "java-socket-chat-jar-with-dependencies.jar"
if here.parent.name != "tools" and bundled.is_file():
    jar = bundled
ui = w / "output/playwright"
ui.mkdir(exist_ok=True, parents=True)


class Server:
    def __init__(self, d, web=None, appjar=jar, more=None):
        self.db = d
        self.http = port()
        self.ws = port()
        self.tcp = port()
        self.log = w / ("isolated-server-" + str(self.http) + ".log")
        self.base = f"http://127.0.0.1:{self.http}/"
        self.jar = appjar
        self.web = web
        self.env = {
            **env,
            **d.config(),
            "CHAT_SERVER_HTTP_PORT": str(self.http),
            "CHAT_SERVER_WS_PORT": str(self.ws),
            "CHAT_SERVER_SOCKET_PORT": str(self.tcp),
            **(more or {}),
        }
        self.p = None

    def cmd(self):
        return [
            java,
            "-Dfile.encoding=UTF-8",
            "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8",
            "-Dchat.config.disableFiles=true",
            *(["-Dchat.server.web.root=" + str(self.web)] if self.web else []),
            "-jar",
            str(self.jar),
        ]

    def start(self):
        if not self.jar.is_file():
            raise SystemExit("Build the application first. Missing executable JAR.")
        self.f = self.log.open("wb")
        self.p = sp.Popen(
            self.cmd(),
            cwd=ui,
            env={**self.env, "CHAT_SERVER_STOPONEOF": "true"},
            stdin=sp.PIPE,
            stdout=self.f,
            stderr=sp.STDOUT,
            creationflags=sp.CREATE_NO_WINDOW,
        )
        try:
            for _ in range(300):
                if self.p.poll() is not None:
                    raise Exception("server exited before ready")
                if b"READY schema=" in self.log.read_bytes():
                    break
                time.sleep(0.1)
            else:
                raise Exception("server ready timed out")
            assert (
                self.get("runtime.js")
                .decode()
                .startswith("globalThis.CHAT_WS_PORT=" + str(self.ws) + ";")
            )
        except BaseException:
            self.show()
            self.close()
            raise
        print("ready", self.base, self.ws, self.tcp, flush=True)
        return self

    def get(self, path=""):
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        return opener.open(self.base + path, timeout=4).read()

    def show(self):
        for line in self.log.read_text(encoding="utf-8", errors="ignore").splitlines():
            if re.search(
                r"START_FAILED|READY schema|SEVERE|^Exception|Error:|^Caused by:|WARNING",
                line,
            ) and not re.search("jdbc:|password|secret|token=|credential", line, re.I):
                print(line.replace(self.db.pw, "-")[:250], flush=True)

    def close(self):
        if self.p and self.p.poll() is None:
            self.p.stdin.close()
            try:
                self.p.wait(timeout=22)
            except sp.TimeoutExpired:
                self.p.terminate()
                self.p.wait(timeout=15)
                raise RuntimeError("JVM failed to drain within the lab deadline")
        if self.p and self.p.stdin and not self.p.stdin.closed:
            self.p.stdin.close()
        if hasattr(self, "f"):
            self.f.close()

    def crash(self):
        if self.p and self.p.poll() is None:
            self.p.terminate()
            self.p.wait(timeout=12)
        self.close()

    def __enter__(self):
        return self.start()

    def __exit__(self, *exc):
        self.close()
