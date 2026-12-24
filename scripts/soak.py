"""Exercise repeated tool calls, model changes, automatic compaction and session round trips."""
from pathlib import Path
import os
import subprocess
import sys
from tempfile import TemporaryDirectory

root = Path(__file__).resolve().parents[1]
jar, = (root / "claw-cli/target").glob("claw-cli-*-SNAPSHOT.jar")
classpath = os.pathsep.join(map(str, [root / "claw-cli/target/test-classes", jar]))
with TemporaryDirectory(prefix="claw soak ") as tmp:
    directory = Path(tmp)
    work = directory / "project"
    work.mkdir()
    (work / "fixture.txt").write_text("offline")
    subprocess.run(["java", "-Xmx256m", "-Duser.home=" + str(directory / "home"), "-cp", classpath,
                    "com.claw.cli.SessionSoak", str(work), sys.argv[1] if len(sys.argv) > 1 else "1000"],
                   cwd=work, check=True)
