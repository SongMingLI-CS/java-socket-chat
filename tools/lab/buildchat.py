"""Windows tools for a local, disposable lab. No automatic installation."""

import os
import re
import shutil
import subprocess as sp
import sys
import tempfile
from pathlib import Path

if not __debug__:
    raise SystemExit("The lab requires Python assertions. Remove -O.")
here = Path(__file__).resolve().parent
a = here.parents[1]
w = Path(tempfile.mkdtemp(prefix="qingyu-", dir=os.environ.get("CHAT_LAB_OUTPUT")))
print("Results:", w, flush=True)
java = shutil.which("java.exe")
if not java and os.environ.get("JAVA_HOME"):
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java.exe")
if not java or not Path(java).is_file():
    raise SystemExit("JDK not found. Set JAVA_HOME or PATH.")
env = {
    k: v
    for k, v in os.environ.items()
    if k.upper()
    in (
        "WINDIR",
        "SYSTEMROOT",
        "PATH",
        "COMSPEC",
        "PATHEXT",
        "USERPROFILE",
        "SYSTEMDRIVE",
        "NUMBER_OF_PROCESSORS",
        "PROCESSOR_ARCHITECTURE",
        "OS",
        "APPDATA",
        "LOCALAPPDATA",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
    )
}
env.update(
    JAVA_HOME=str(Path(java).resolve().parents[1]),
    TEMP=str(w),
    TMP=str(w),
    MAVEN_SKIP_RC="true",
    MYSQL_TEST_LOGIN_FILE=str(w / "no-login-file.cnf"),
)


def build(args, extra=None, key="build"):
    mvn = shutil.which("mvn.cmd") or next(
        (Path.home() / ".m2/wrapper/dists/apache-maven-3.9.11").glob("*/bin/mvn.cmd"),
        None,
    )
    if not mvn:
        raise SystemExit("Maven 3.9 not found. Set PATH before running verify.")
    conf = w / "empty.xml"
    conf.write_text("<settings/>", encoding="utf8")
    cache = Path(os.environ.get("CHAT_LAB_MAVEN", w / "maven")).resolve()
    cmd = [
        str(mvn),
        "-B",
        "-ntp",
        "-s",
        str(conf),
        "-gs",
        str(conf),
        "-Dmaven.repo.local=" + str(cache),
        "-Dstyle.color=never",
        *args,
    ]
    proc = sp.run(
        cmd,
        cwd=a,
        # Limit only the build and its forked test JVM. Otherwise each
        # JVM can size itself for the entire machine while the lab DB is active.
        env={
            **env,
            **(extra or {}),
            "JAVA_TOOL_OPTIONS": "-Xms32m -Xmx512m -XX:ActiveProcessorCount=4",
        },
        stdout=sp.PIPE,
        stderr=sp.STDOUT,
        timeout=1200,
    )
    log = proc.stdout.decode("utf-8", errors="replace")
    lines = [
        line
        for line in log.splitlines()
        if re.match(
            r"^\[INFO\] (Tests run|BUILD |Total time|Building jar|Building java|Compiling)",
            line,
        )
    ]
    if proc.returncode:
        # Keep the first compiler locations, no Java source, SQL text or environment values.
        for line in log.splitlines():
            location = re.search(r"([A-Za-z0-9_]+[.]java):\[(\d+),(\d+)\]", line)
            if location:
                lines.append("[ERROR] " + location.group(0))
            if len(lines) > 80:
                break
        lines.append(
            "[ERROR] Maven exit "
            + str(proc.returncode)
            + ". Check the JDK, offline cache and test reports."
        )
    (w / (key + ".log")).write_text("\n".join(lines) + "\n", encoding="utf-8")
    for line in lines:
        print(line)
    return proc.returncode


if __name__ == "__main__":
    sys.exit(build(["-o", "-DskipTests", "package"]))
