"""Test the JLine client, loopback API and stdio MCP through repeated idle periods."""
import argparse
from datetime import datetime, timezone
import fcntl
import hashlib
from http.server import ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import shlex
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
import uuid

from smoke import ROOT, Model


class Report:
    """Append verified samples. A restart always starts a new client and segment."""

    def __init__(self, args, jar):
        self.config = dict(sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
                           interval=args.interval, seconds=args.seconds, target_turns=args.turns)
        self.previous = {}
        self.file = None
        if args.report:
            self.file = args.report.open("r+b" if args.resume else "xb")
            fcntl.flock(self.file, fcntl.LOCK_EX | fcntl.LOCK_NB)
            if args.resume:
                for line in self.file:
                    if not line.endswith(b"\n"):
                        # Only an unterminated last record can be discarded after a crash.
                        self.file.seek(-len(line), os.SEEK_CUR)
                        self.file.truncate()
                        break
                    sample = json.loads(line)
                    if sample["config"] != self.config:
                        raise ValueError("JAR or test parameters changed. Choose a new report.")
                    if self.previous.get("complete") or sample["turns"] != self.previous.get("turns", 0) + 1:
                        raise ValueError("Unexpected turn sequence in report")
                    self.previous = sample
                if self.previous.get("complete"):
                    raise ValueError("Test already completed. Choose a new report.")
        self.segment = self.previous.get("segment", 0) + 1

    def record(self, sample):
        line = json.dumps(dict(config=self.config, segment=self.segment,
                               utc=datetime.now(timezone.utc).isoformat(), **sample))
        if self.file:
            self.file.write((line + "\n").encode())
            self.file.flush()
            os.fsync(self.file.fileno())
        if sample["segment_turns"] == 1 or sample["turns"] % 50 == 0 or sample["complete"]:
            print(line, flush=True)

    def close(self):
        if self.file:
            self.file.close()


def check(server, directory, local_jar, args, report):
    socket = "claw-check-" + uuid.uuid4().hex

    def tmux(*args, check=True):
        return subprocess.run(["tmux", "-L", socket, "-f", "/dev/null", *args], text=True, capture_output=True,
                              timeout=8, check=check).stdout.strip()

    def send(text):
        tmux("send-keys", "-l", text)
        tmux("send-keys", "Enter")

    prompt = "soak>"

    def wait_for(command=None, expected="", timeout=15):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            screen = tmux("capture-pane", "-p")
            if screen.endswith(prompt):
                if command is None:
                    return
                _, marker, output = screen.rpartition(prompt + " " + command + "\n")
                if marker and expected in output:
                    return
            time.sleep(0.08)
        raise AssertionError(f"Missing {expected!r} for {command!r} on screen:\n{screen}")

    home = directory / "home"
    work = directory / "workspace"
    work.mkdir()
    (work / "Hello.java").write_text("class Hello {}")
    config = directory / "mcp.json"
    config.write_text(json.dumps({"mcpServers": {"local": {
        "command": sys.executable, "args": [str(ROOT / "scripts/echo_mcp.py")]}}}))
    command = "exec " + shlex.join(["env", "OPENAI_API_KEY=fake-only",
                    f"OPENAI_API_ENDPOINT=http://127.0.0.1:{server.server_port}/openai",
                    "java", "-Xmx256m", "-Duser.home=" + str(home), "-jar", str(local_jar),
                    "--provider", "openai", "--model", "soak", "-d", str(work), "--mcp-config", str(config),
                    "--allow", "mcp__local__echo"])
    try:
        tmux("new-session", "-d", "-s", "test", "-x", "140", "-y", "40", command)
        pid = tmux("display-message", "-p", "#{pane_pid}")
        proc = Path("/proc") / pid
        wait_for()
        previous = report.previous
        turn = previous.get("turns", 0)
        peak_fds = previous.get("peak_fds", 0)
        peak_rss = previous.get("peak_rss_kib", 0)
        segment_turns = 0
        start = last = time.monotonic()
        while True:
            turn += 1
            segment_turns += 1
            if segment_turns % 20 == 0:
                send("/resume last")
                wait_for("/resume last", "Restored ")
            if segment_turns % 50 == 0:
                send("/compact")
                wait_for("/compact", "Compacted older history.")
            question, expected = [("scan", "Hello.java"), ("mcp", "Echo: hello"),
                                  ("write", "Permission denied: write_file"), ("ping", "ok")][(turn-1) % 4]
            server.requests.clear()
            send(question)
            wait_for(question, expected)
            assert len(server.requests) == (1 if question == "ping" else 2), question
            assert not (work / "test.txt").exists()
            snapshot, = (home / ".claw-java/sessions").glob("*.json")
            data = json.loads(snapshot.read_text())
            answer = data["messages"][-1]
            assert answer["role"] == "assistant" and expected in answer["content"], answer
            current = time.monotonic()
            if current - last > args.interval + 60:
                raise RuntimeError("Sampling gap exceeded one minute beyond the configured interval")
            last = current
            elapsed = previous.get("elapsed_s", 0) + current - start
            if proc.exists():
                fds = len(list((proc / "fd").iterdir()))
                rss = int((proc / "statm").read_text().split()[1]) * os.sysconf("SC_PAGE_SIZE") // 1024
                peak_fds = max(peak_fds, fds)
                peak_rss = max(peak_rss, rss)
            else:
                fds = rss = None
            finished = turn >= args.turns if args.turns else elapsed >= args.seconds
            if finished:
                send("/exit")
                for _ in range(50):
                    if not tmux("list-sessions", check=False):
                        break
                    time.sleep(0.1)
                else:
                    raise AssertionError("Client did not exit after /exit")
            report.record(dict(turns=turn, elapsed_s=round(elapsed, 6), segment_turns=segment_turns,
                               segment_s=round(current - start, 6), action=question, rss_kib=rss, fds=fds,
                               peak_rss_kib=peak_rss, peak_fds=peak_fds,
                               messages=data["messageCount"], complete=finished))
            if finished:
                break
            time.sleep(args.interval if args.turns else min(args.interval, args.seconds - elapsed))
    finally:
        tmux("kill-server", check=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--seconds", type=int)
    target.add_argument("--turns", type=int)
    parser.add_argument("--interval", type=float, default=1)
    parser.add_argument("--report", type=Path, help="Create a new JSONL progress log")
    parser.add_argument("--resume", action="store_true", help="Add a new process segment to an unfinished log")
    args = parser.parse_args()
    if args.turns is None and args.seconds is None:
        args.seconds = 60
    if any(n is not None and n <= 0 for n in [args.turns, args.seconds]):
        parser.error("target must be positive")
    if not math.isfinite(args.interval) or args.interval < 0:
        parser.error("interval must be finite and non-negative")
    if args.resume and not args.report:
        parser.error("--resume requires --report")
    with ThreadingHTTPServer(("127.0.0.1", 0), Model) as httpd, TemporaryDirectory() as tmp:
        jar, = (ROOT / "claw-cli/target").glob("claw-cli-*-SNAPSHOT.jar")
        local_jar = Path(tmp) / jar.name
        local_jar.write_bytes(jar.read_bytes())
        report = Report(args, local_jar)
        httpd.requests = []
        httpd.retried = False
        Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            check(httpd, Path(tmp), local_jar, args, report)
        except KeyboardInterrupt:
            sys.exit(130)
        finally:
            httpd.shutdown()
            report.close()
