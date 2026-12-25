"""Exercise JLine, SSE interruption, tool permissions and snapshots through an isolated tmux server."""
import json
from pathlib import Path
from shlex import join
from tempfile import TemporaryDirectory
from threading import Thread
from http.server import ThreadingHTTPServer
import subprocess
import time
import uuid

from smoke import ROOT, Model


def check(server, temporary):
    work = temporary / "project with spaces"
    work.mkdir()
    (work / "Hello.java").write_text("class Hello {}")
    socket = "claw-test-" + uuid.uuid4().hex
    jar, = (ROOT / "claw-cli/target").glob("claw-cli-*-SNAPSHOT.jar")

    def tmux(*args, check=True):
        return subprocess.run(["tmux", "-L", socket, "-f", "/dev/null", *args],
                              capture_output=True, text=True, timeout=5, check=check).stdout

    def send(text):
        tmux("send-keys", "-l", text)
        tmux("send-keys", "Enter")

    def wait(text):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            screen = tmux("capture-pane", "-p", "-S", "-100")
            if text in screen:
                return screen
            time.sleep(0.1)
        raise AssertionError(f"Missing {text!r} on screen:\n{screen}")

    client = ["env", "OPENAI_API_KEY=fake-only",
                    f"OPENAI_API_ENDPOINT=http://127.0.0.1:{server.server_port}/openai",
                    "java", "-Duser.home=" + str(temporary / "home"), "-jar", str(jar),
                    "--provider", "openai", "--model", "test-model", "-d", str(work)]
    command = join(client)
    try:
        tmux("new-session", "-d", "-s", "test", "-x", "128", "-y", "48", command)
        wait("test-model>")
        send("slow")
        wait("waiting...")
        tmux("send-keys", "C-c")
        wait("Cancelled.")
        send("/debug last")
        wait("RunCancelled")
        send("scan")
        wait("Allow?")
        send("never")
        wait("Permission denied: find")
        send("write")
        wait("Tool request: write_file")
        # Save from a second client while the first one waits for permission.
        other = subprocess.run([*client, "--resume", "last", "--json", "-p", "ping"],
                               check=True, capture_output=True, text=True, timeout=15)
        original_id = json.loads(other.stdout)["sessionId"]
        send("y")
        wait("File written successfully")
        wait("Saved a new branch ")
        sessions = temporary / "home/.claw-java/sessions"
        assert len(list(sessions.glob("*.json"))) == 2
        original = json.loads((sessions / (original_id + ".json")).read_text())
        assert original["messages"][-2]["content"] == "ping"
        send("/usage")
        wait("Usage reported for 4/4 responses")
        assert (work / "test.txt").read_text() == "test"
        send("/diff")
        wait("+ test")
        send("/undo")
        wait("Undone: created test.txt")
        assert not (work / "test.txt").exists()
        send("/tasks add verify")
        wait("[ ] verify")
        send("/tasks start 1")
        wait("[>] verify")
        send("/model switched")
        wait("switched>")
        send("/pin important")
        wait("1. important")
        send("/clear")
        wait("New session.")
        send("/resume last")
        wait("Restored ")
        send("/tasks")
        send("/pin")
        screen = wait("switched> /pin")
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            restored = screen.rsplit("Restored ", 1)[-1]
            if "[>] verify" in restored and "1. important" in restored:
                break
            time.sleep(0.1)
            screen = tmux("capture-pane", "-p", "-S", "-100")
        else:
            raise AssertionError(screen)
        send("/exit")
        for _ in range(50):
            if not tmux("list-sessions", check=False):
                break
            time.sleep(0.1)
        print("PASS: tmux, Ctrl-C, deny, allow, conflict, usage, diff, undo, tasks, model switch, pin, clear and resume")
    finally:
        tmux("kill-server", check=False)


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), Model) as httpd, TemporaryDirectory() as tmp:
        httpd.requests = []
        httpd.retried = False
        Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            check(httpd, Path(tmp))
        finally:
            httpd.shutdown()
