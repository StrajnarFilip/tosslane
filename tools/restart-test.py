#!/usr/bin/env python3
"""Exercise process death, changed partial data and a large-file offset over IPv4."""
import argparse
import hashlib
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser()
parser.add_argument("--large", action="store_true", help="Use 4 GiB plus 73 bytes. Needs 5 GiB free.")
args = parser.parse_args()
chunk = 1048576
size = (4096 if args.large else 64) * chunk + 73
cli = os.environ.get("TOSSLANE_BIN", str(Path(__file__).resolve().parents[1] / "tools" / "tosslane"))
with socket.socket() as probe:
    probe.bind(("127.0.0.1", 0))
    port = str(probe.getsockname()[1])

with tempfile.TemporaryDirectory(prefix="tosslane-recovery-") as name:
    root = Path(name)
    src = root / "test.bin"
    out = root / "out"
    with src.open("wb") as stream:
        stream.truncate(size)
        for i in range(size // chunk + 1):
            stream.seek(i * chunk)
            stream.write(hashlib.sha256(str(i).encode()).digest())
    children = []
    def run(profile, log, *command):
        env = dict(os.environ, TOSSLANE_LOOPBACK="1", TOSSLANE_HOME=str(root/profile), TOSSLANE_DOWNLOADS=str(out))
        if profile == "receiver":
            env["TOSSLANE_PORT"] = port
        with (root/log).open("wb") as output:
            child = subprocess.Popen([cli, *command], stdout=output, stderr=subprocess.STDOUT, stdin=subprocess.PIPE, env=env)
        children.append(child)
        return child

    def wait_for(log, needle, seconds=25):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            report = (root/log).read_text()
            if needle in report:
                return
            time.sleep(.02)
        raise RuntimeError((root/log).read_text()[-1000:])

    try:
        receiver = run("receiver", "first-r", "receive", "--once")
        wait_for("first-r","Listening")
        receiver.stdin.write(b"o\n")
        receiver.stdin.flush()
        sender = run("sender","first-s","send","loopback:"+port,str(src))
        wait_for("first-r",str(4*chunk)+"/",120)
        for p in (receiver,sender):
            p.kill()
            p.wait()
        partial = next(out.glob(".tosslane-*/test.bin"))
        checkpoint = partial.stat().st_size
        assert 2 * chunk <= checkpoint < size
        with partial.open("r+b") as stream:
            stream.write(b"corrupt")
        transfer = next((root/"sender").glob("job-*.bin")).stem[4:]
        receiver = run("receiver","second-r","receive","--once")
        receiver.stdin.close()
        wait_for("second-r","Listening")
        sender = run("sender","second-s","resume",transfer)
        assert sender.wait(timeout=600) == 0, (root/"second-s").read_text()[-1000:]
        assert receiver.wait(timeout=60) == 0, (root/"second-r").read_text()[-1000:]
        assert "Accept?" not in (root/"second-r").read_text()
        lines = (root/"second-s").read_text().splitlines()
        progress = next(line for line in lines if line.startswith("TRANSFERRING"))
        reused = int(progress.split()[-1].split('/')[0])
        assert 0 < reused <= checkpoint - chunk
        def sha(path):
            with path.open("rb") as stream:
                return hashlib.file_digest(stream, "sha256").hexdigest()
        final = out / src.name
        assert final.stat().st_size == size
        result = sha(final)
        assert result == sha(src)
        print("Verified",size,"bytes. Reused",reused,"bytes after killing both processes. SHA-256",result)
    finally:
        for p in children:
            if p.poll() is None:
                p.kill()
                p.wait()
