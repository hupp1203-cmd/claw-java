"""Keep one real JLine client, local API and stdio MCP process running through repeated idle periods."""
import argparse
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
import uuid
from http.server import ThreadingHTTPServer

from smoke import ROOT, Model


def check(server, directory, seconds, interval):
    socket = "claw-check-" + uuid.uuid4().hex

    def tmux(*args, check=True):
        return subprocess.run(["tmux", "-L", socket, "-f", "/dev/null", *args], text=True, capture_output=True,
                              timeout=8, check=check).stdout.strip()

    def send(text):
        tmux("send-keys", "-l", text)
        tmux("send-keys", "Enter")

    def wait_for(predicate, timeout=15):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            screen = tmux("capture-pane", "-p")
            if predicate(screen):
                return screen
            time.sleep(0.15)
        raise AssertionError(f"Missing expected output on screen:\n{screen}")

    jar, = (ROOT / "claw-cli/target").glob("claw-cli-*-SNAPSHOT.jar")
    local_jar = directory / jar.name
    # Keep a stable artifact even if another build is running in the checkout.
    local_jar.write_bytes(jar.read_bytes())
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
        prompt = "soak>"
        wait_for(lambda screen: screen.endswith(prompt))
        start = time.monotonic()
        last_report = 0
        turn = 0
        peak_fds = peak_rss = 0
        while True:
            turn += 1
            if turn % 20 == 0:
                send("/resume last")
                wait_for(lambda screen: screen.endswith(prompt) and "Restored " in screen.splitlines()[-2])
            if turn % 50 == 0:
                send("/compact")
                wait_for(lambda screen: screen.endswith(prompt) and "Compacted older history." in screen)
            question, expected = [("scan", "Hello.java"), ("mcp", "Echo: hello"),
                                  ("write", "Permission denied: write_file"), ("ping", "ok")][(turn-1) % 4]
            server.requests.clear()
            send(question)
            wait_for(lambda screen: bool(server.requests) and screen.endswith(prompt)
                     and expected in screen.rsplit(prompt + " " + question, 1)[-1])
            assert not (work / "test.txt").exists()
            current = time.monotonic()
            elapsed = current - start
            if proc.exists():
                fds = len(list((proc / "fd").iterdir()))
                rss = int((proc / "statm").read_text().split()[1]) * os.sysconf("SC_PAGE_SIZE") // 1024
                peak_fds = max(peak_fds, fds)
                peak_rss = max(peak_rss, rss)
            else:
                fds = rss = None
            finished = elapsed >= seconds
            if turn == 1 or finished or elapsed - last_report >= 300:
                snapshot, = (home / ".claw-java/sessions").glob("*.json")
                data = json.loads(snapshot.read_text())
                assert data["messages"][-1]["role"] == "assistant"
                print(json.dumps(dict(turns=turn, elapsed_s=round(elapsed, 2), rss_kib=rss, fds=fds,
                                      peak_rss_kib=peak_rss, peak_fds=peak_fds,
                                      messages=data["messageCount"], complete=finished)), flush=True)
                last_report = elapsed
            if finished:
                break
            time.sleep(min(interval, seconds-elapsed))
        send("/exit")
        for _ in range(50):
            if not tmux("list-sessions", check=False):
                break
            time.sleep(0.1)
    finally:
        tmux("kill-server", check=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--interval", type=float, default=1)
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1", 0), Model) as httpd, TemporaryDirectory() as tmp:
        httpd.requests = []
        httpd.retried = False
        Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            check(httpd, Path(tmp), args.seconds, args.interval)
        finally:
            httpd.shutdown()
