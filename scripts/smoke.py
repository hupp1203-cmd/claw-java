"""Black-box CLI checks using a loopback-only fake model. Requires Python 3.10+ and mvn package."""
import base64
import json
import os
from pathlib import Path
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from tempfile import TemporaryDirectory
from threading import Thread, Barrier
from concurrent.futures import ThreadPoolExecutor

ROOT = Path(__file__).resolve().parents[1]


class Model(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, body, status=200, stream=False):
        data = (body if stream else json.dumps(body)).encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        last = data["messages"][-1]
        prompt = last["content"]
        self.server.requests.append(data)
        if prompt in ("parallel A", "parallel B", "child scan", "child write"):
            self.server.barrier.wait(timeout=15)
        if isinstance(prompt, list) and prompt[0].get("type") == "text":
            if self.path == "/anthropic":
                return self.respond({"content": [{"type": "text", "text": "image received"}]})
            return self.respond({"choices": [{"message": {"content": "image received"}, "finish_reason": "stop"}]})
        if prompt == "auth":
            return self.respond({"error": "do-not-leak-this-response"}, 401)
        if prompt == "retry" and not self.server.retried:
            self.server.retried = True
            return self.respond({"error": "rate limited"}, 429)
        if prompt == "slow":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            self.wfile.write(b'data: {"choices":[{"delta":{"content":"waiting..."}}]}\n\n')
            self.wfile.flush()
            self.connection.settimeout(20)
            if not self.connection.recv(1):
                print("client disconnected", flush=True)
            return
        if self.path == "/anthropic":
            if prompt == "scan":
                return self.respond({"content": [{"type": "tool_use", "id": "x", "name": "find",
                                                  "input": {"glob": "*.java"}}]})
            result = prompt[0]
            assert last["role"] == "user" and result["tool_use_id"] == "x"
            return self.respond({"content": [{"type": "text", "text": result["content"]}]})
        message = {"content": "ok"}
        finish = "stop"
        if last["role"] == "tool":
            message = {"content": "got " + prompt}
        elif prompt in ("scan", "bash", "write", "mcp", "dispatch", "child scan", "child write"):
            name, args = {
                "dispatch": ("dispatch_agents", {"tasks": [{"name": "first", "task": "child scan"},
                                                            {"name": "second", "task": "child write"}]}),
                "mcp": ("mcp__local__echo", {"text": "hello"}),
                "scan": ("find", {"glob": "*.java"}),
                "bash": ("bash", {"command": "echo $$ > shell.pid; sleep 12; echo late > late.txt"}),
                "write": ("write_file", {"path": "test.txt", "content": "test"}),
            }[prompt.removeprefix("child ")]
            message = {"content": "checking", "tool_calls": [{"index": 0, "id": "abc",
                       "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]}
            finish = "tool_calls"
        if data.get("stream"):
            chunk = {"choices": [{"delta": message, "finish_reason": finish}]}
            usage = {"choices": [], "usage": {"prompt_tokens": 100, "completion_tokens": 15}}
            return self.respond(f"data: {json.dumps(chunk)}\n\ndata: {json.dumps(usage)}\n\ndata: [DONE]\n\n",
                                stream=True)
        self.respond({"choices": [{"message": message, "finish_reason": finish}],
                      "usage": {"prompt_tokens": 100, "completion_tokens": 15}})


def smoke(server):
    with TemporaryDirectory(prefix="claw smoke ") as tmp:
        home = Path(tmp) / "home"
        work = Path(tmp) / "sample project"
        work.mkdir()
        (work / "Hello.java").write_text("class Hello {}")
        base = f"http://127.0.0.1:{server.server_port}"
        env = dict(os.environ, OPENAI_API_KEY="fake-only", ANTHROPIC_API_KEY="fake-only",
                   OPENAI_API_ENDPOINT=base+"/openai", ANTHROPIC_API_ENDPOINT=base+"/anthropic")
        jar, = (ROOT / "claw-cli/target").glob("claw-cli-*-SNAPSHOT.jar")

        def run(*args, code=0, provider="openai", stdin=None):
            command = ["java", "-Duser.home="+str(home), "-jar", str(jar), "-d", str(work),
                       "--json", "--provider", provider, *args]
            proc = subprocess.run(command, cwd=work, capture_output=True, text=True, env=env,
                                  input=stdin, timeout=25)
            assert proc.returncode == code, (proc.returncode, proc.stdout, proc.stderr)
            assert "fake-only" not in proc.stdout + proc.stderr
            assert "do-not-leak" not in proc.stdout + proc.stderr
            return json.loads(proc.stdout)

        first = run(stdin="scan")
        assert first["ok"] and "Hello.java" in first["answer"]
        assert server.requests[-1]["messages"][-2]["content"] == "checking"
        assert len(server.requests[0]["tools"]) == 3
        assert first["usage"]["tokens"]["inputTokens"] == 200
        assert first["usage"]["tokens"]["outputTokens"] == 30
        resumed = run("--resume", first["sessionId"][:8], "-p", "retry")
        assert resumed["sessionId"] == first["sessionId"] and server.retried
        assert len(server.requests) == 4
        rejected = run("--resume",first["sessionId"],"-d",str(home),"-p","wrong workspace",code=2)
        assert "workspace differs" in rejected["error"]
        count = len(server.requests)
        failure = run("-p", "auth", code=1)
        assert not failure["ok"] and "401" in failure["error"] and len(server.requests) == count + 1
        assert "Hello.java" in run("-p", "scan", provider="anthropic")["answer"]
        assert "denied" in run("-p", "write")["answer"] and not (work / "test.txt").exists()
        # Children must make concurrent requests without inheriting the parent's write grant.
        server.barrier = Barrier(2)
        start = len(server.requests)
        dispatched = run("-p", "dispatch", "--allow", "dispatch_agents,write_file")
        answer = dispatched["answer"]
        assert answer.index("[first]") < answer.index("Hello.java") < answer.index("[second]")
        assert "Permission denied: write_file" in answer and not (work / "test.txt").exists()
        assert dispatched["usage"]["tokens"]["inputTokens"] == 600
        children = server.requests[start+1:-1]
        assert len(children) == 4
        for request in children:
            assert {t["function"]["name"] for t in request["tools"]} == {"read_file", "find", "grep"}
        child_runs = []
        for trace in (home / ".claw-java/runs").glob("*.jsonl"):
            rows = [json.loads(line) for line in trace.read_text().splitlines()]
            if rows[0]["parentId"] == dispatched["runId"]:
                assert rows[-1]["event"] == "RunFinished"
                child_runs.append(rows[0]["runId"])
        assert len(set(child_runs)) == 2
        run("-p", "write", "--allow", "write_file")
        assert {t["function"]["name"] for t in server.requests[-1]["tools"]} == {"read_file","find","grep","write_file"}
        assert (work / "test.txt").read_text() == "test"
        pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="
        (work / "one pixel.png").write_bytes(base64.b64decode(pixel))
        for kind in ("openai", "anthropic"):
            result = run("--image", "one pixel.png", "-p", "inspect", provider=kind)
            assert result["answer"] == "image received"
            parts = server.requests[-1]["messages"][-1]["content"]
            assert parts[0] == {"type": "text", "text": "inspect"}
            if kind == "openai":
                assert parts[1]["image_url"]["url"] == "data:image/png;base64," + pixel
            else:
                assert parts[1]["source"] == {"type": "base64", "media_type": "image/png", "data": pixel}
            assert pixel not in (home / ".claw-java/runs" / (result["runId"] + ".jsonl")).read_text()
            if kind == "openai":
                run("--resume", result["sessionId"], "-p", "ping")
                assert server.requests[-1]["messages"][-3]["content"] == parts
        config = Path(tmp) / "mcp.json"
        config.write_text(json.dumps({"mcpServers": {"local": {
            "command": sys.executable, "args": [str(ROOT / "scripts/echo_mcp.py")]}}}))
        assert "denied" in run("-p","mcp","--mcp-config",str(config))["answer"]
        assert "Echo: hello" in run("-p","mcp","--mcp-config",str(config),"--allow","mcp__local__echo")["answer"]
        stopped = run("-p", "bash", "--allow", "bash", "--timeout", "3", code=124)
        assert not stopped["ok"] and "timed out" in stopped["error"]
        pid = int((work / "shell.pid").read_text())
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            pass
        else:
            raise AssertionError("Bash still alive after deadline")
        assert not (work / "late.txt").exists()
        server.barrier = Barrier(2)
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures = [pool.submit(run, "--resume", first["sessionId"], "-p", "parallel " + name)
                       for name in ("A","B")]
            branches = [future.result() for future in futures]
            ids = [branch["sessionId"] for branch in branches]
            assert all(branch["usage"]["tokens"]["inputTokens"] == 100 for branch in branches), [
                branch["usage"] for branch in branches]
        assert len(set(ids)) == 2 and first["sessionId"] in ids
        for name, sid in zip(("A","B"),ids):
            snapshot = json.loads((home / ".claw-java/sessions" / (sid+".json")).read_text())
            assert snapshot["messages"][-2]["content"] == "parallel " + name
        fork = run("--resume",first["sessionId"],"--fork","-p","new topic")
        assert fork["sessionId"] not in ids
        events = (home / ".claw-java/runs" / (resumed["runId"] + ".jsonl")).read_text()
        assert "RetryScheduled" in events and "fake-only" not in events
        print("PASS: stdin, JSON, space in workdir, tools, permissions, session, 429, 401, Anthropic, images, sub-agents, MCP, timeout, session conflict, usage")


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), Model) as httpd:
        httpd.requests = []
        httpd.retried = False
        if sys.argv[1:] == ["--server"]:
            print(httpd.server_port, flush=True)
            httpd.serve_forever()
        else:
            Thread(target=httpd.serve_forever, daemon=True).start()
            try:
                smoke(httpd)
            finally:
                httpd.shutdown()
