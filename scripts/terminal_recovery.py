"""Interrupt a real tmux test, recover the report, and check that missing time is never counted."""
import json
from pathlib import Path
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory

from smoke import ROOT


def check(path):
    command = [sys.executable, str(ROOT / "scripts/terminal_soak.py"),
               "--turns", "64", "--interval", "0.02", "--report", str(path)]

    def invoke(extra, error=None):
        proc = subprocess.run(command + extra, text=True, capture_output=True, timeout=90)
        if error is None:
            assert proc.returncode == 0, proc.stderr
        else:
            assert proc.returncode != 0 and error in proc.stderr, (proc.returncode, proc.stderr)

    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as first:
        try:
            sample = json.loads(first.stdout.readline())
            assert sample["turns"] == 1 and sample["complete"] is False
        finally:
            first.send_signal(signal.SIGINT)
            assert first.wait(timeout=12) == 130
    recorded = path.read_bytes()
    last = json.loads(recorded.splitlines()[-1])
    assert not last["complete"]
    invoke(["--resume", "--interval", "1"], "parameters changed")
    assert path.read_bytes() == recorded
    with path.open("ab") as report:
        report.write(b'{"turns":')
    invoke(["--resume"])
    assert path.read_bytes().startswith(recorded)
    rows = [json.loads(line) for line in path.read_bytes().splitlines()]
    assert [row["turns"] for row in rows] == list(range(1, 65))
    assert not any(row["complete"] for row in rows[:-1])
    final = rows[-1]
    assert final["complete"] and final["segment"] == 2
    assert final["segment_turns"] == 64 - last["turns"]
    assert abs(final["elapsed_s"] - final["segment_s"] - last["elapsed_s"]) < 0.00001
    invoke(["--resume"], "already completed")
    print("PASS: interrupted client, parameter check, partial record, new segment, resume and clean exit")


if __name__ == "__main__":
    with TemporaryDirectory() as tmp:
        check(Path(tmp) / "progress.jsonl")
