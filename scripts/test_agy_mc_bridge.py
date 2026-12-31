#!/usr/bin/env python3
"""
Tests for agy-mc-bridge.py with a fake agy; touches only a temporary HOME. Linux only.

  python3 scripts/test_agy_mc_bridge.py

The detached-child test needs a delegated cgroup, like the service has:
  sudo systemd-run --uid=$USER -p Delegate=yes --pipe --wait python3 $PWD/scripts/test_agy_mc_bridge.py
"""

import hashlib
import http.server
import json
import os
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

BRIDGE = Path(__file__).with_name("agy-mc-bridge.py")
FAKE_AGY = f"""#!{sys.executable}
import os, signal, subprocess, sys, time
print("READY player=" + os.environ["AGY_MC_PLAYER"], "cwd=" + os.getcwd(), "pid=%d." % os.getpid(), flush=True)
for line in sys.stdin:
    word = line.split()
    if word[0] == "exit":
        sys.exit(int(word[1]))
    if word[0] == "deaf":
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGHUP, signal.SIG_IGN)
        import tty; tty.setraw(0)
        print("DEAF.", flush=True)
        time.sleep(600)
    if word[0] == "detach":
        child = subprocess.Popen(["sleep", "600"], start_new_session=True, stdin=subprocess.DEVNULL,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        print("DETACHED pid=%d." % child.pid, flush=True)
"""


def alive(pid: int) -> bool:
    try:
        return Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[0] != "Z"
    except FileNotFoundError:
        return False


def wait_until(condition, seconds: float = 8) -> bool:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if condition():
            return True
        time.sleep(0.05)
    return bool(condition())


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Session:
    def __init__(self, port: int, **hello):
        self.conn = socket.create_connection(("127.0.0.1", port), timeout=10)
        self.output = b""
        self.send(b"A", json.dumps({"token": "secret", "mcpUrl": "http://127.0.0.1:1/mcp", "mcpToken": "t", **hello}).encode())

    def send(self, kind: bytes, payload: bytes = b"") -> None:
        self.conn.sendall(kind + struct.pack(">I", len(payload)) + payload)

    def frame(self) -> tuple[bytes, bytes]:
        header = self.conn.recv(5, socket.MSG_WAITALL)
        if len(header) < 5:
            return b"", b""
        size = struct.unpack(">I", header[1:])[0]
        return header[:1], self.conn.recv(size, socket.MSG_WAITALL) if size else b""

    def until(self, text: str) -> str:
        while text.encode() not in self.output:
            kind, payload = self.frame()
            if kind != b"O":
                raise AssertionError(f"Got {kind} {payload} while waiting for {text}; output: {self.output}")
            self.output += payload
        return self.output.decode()

    def pid(self) -> int:
        return int(self.until(".").split("pid=")[-1].split(".")[0])


class BridgeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.config = self.home / ".gemini/config/mcp_config.json"
        agy = self.home / "agy"
        agy.write_text(FAKE_AGY)
        agy.chmod(0o755)
        self.port = free_port()
        self.log = open(self.home / "bridge.log", "w+")
        self.addCleanup(self.log.close)
        self.bridge = subprocess.Popen(
            [sys.executable, "-u", str(BRIDGE), "--port", str(self.port), "--token", "secret", "--agy", str(agy),
             "--workspace", str(self.home / "ws"), "--allowed-root", str(self.home)],
            env={**os.environ, "HOME": str(self.home)}, stdout=self.log, stderr=subprocess.STDOUT)
        self.addCleanup(self.bridge.wait)
        self.addCleanup(self.bridge.terminate)
        self.assertTrue(wait_until(lambda: "listening" in self.read_log().lower()), self.read_log())

    def read_log(self) -> str:
        return (self.home / "bridge.log").read_text()

    def usage(self) -> tuple[int, int]:
        proc = Path(f"/proc/{self.bridge.pid}")
        return len(list((proc / "task").iterdir())), len(list((proc / "fd").iterdir()))

    def test_players_get_their_own_identity_and_workspace(self):
        for name in ("Alice", "Bob"):
            output = Session(self.port, playerName=name).until(".")
            self.assertIn(f"player={name} cwd={self.home}/ws/players/{name} ", output.replace("\r\n", ""))
            self.assertIn("unionclef_command", (self.home / "ws/players" / name / "AGENTS.md").read_text())

    def test_the_playbook_follows_updates_but_never_replaces_what_somebody_wrote(self):
        rules = self.home / "ws/players/Alice/AGENTS.md"

        def after_a_session(text) -> bytes:
            if text is not None:
                rules.write_bytes(text)
            Session(self.port, playerName="Alice").until(".")
            return rules.read_bytes()

        fresh = after_a_session(None)
        old = b"an older playbook\n"
        self.assertEqual(fresh, after_a_session(b"<!-- agy-playbook " + hashlib.sha256(old).hexdigest().encode() + b": x -->\n" + old))
        for own in (fresh + b"- Speak like a pirate.\n", b"# My rules\n", b"\xff not UTF-8", b""):
            self.assertEqual(own, after_a_session(own))
        self.assertFalse(rules.with_name("AGENTS.md.old").exists())
        generated = b"<!-- generated by agy-mc-bridge; it is rewritten -->\nmaybe edited\n"  # by 3.0.0
        self.assertEqual(fresh, after_a_session(generated))
        self.assertEqual(generated, rules.with_name("AGENTS.md.old").read_bytes())

    def test_read_only_project_starts_and_is_left_untouched(self):
        project = self.home / "server"
        project.mkdir()
        project.chmod(0o555)
        self.addCleanup(project.chmod, 0o755)
        self.assertIn("READY", Session(self.port, projectTarget=str(project)).until("."))
        self.assertEqual([], list(project.iterdir()))

    def test_rejects_bad_token_and_foreign_paths(self):
        self.assertEqual(b"X", Session(self.port, token="wrong").frame()[0])
        kind, message = Session(self.port, projectTarget="/etc").frame()
        self.assertEqual(b"X", kind)
        self.assertIn(b"outside allowed roots", message)

    def test_finished_sessions_release_everything_while_clients_stay_connected(self):
        before = self.usage()
        sessions = [Session(self.port) for _ in range(10)]
        for session in sessions:
            session.until(".")
            session.send(b"I", b"exit 3\n")
        for session in sessions:
            kind, payload = session.frame()
            while kind == b"O":
                kind, payload = session.frame()
            self.assertEqual((b"E", 3), (kind, struct.unpack(">i", payload)[0]))
        self.assertTrue(wait_until(lambda: self.usage() == before), f"{before} -> {self.usage()}")
        self.assertEqual(10, self.read_log().count("agy exited with code 3"), self.read_log())

    def test_hung_agy_never_blocks_the_game_and_is_killed(self):
        for goodbye in (lambda s: s.send(b"K"), lambda s: s.conn.close()):
            session = Session(self.port)
            pid = session.pid()
            session.send(b"I", b"deaf\n")
            session.until("DEAF.")
            started = time.monotonic()
            for _ in range(400):
                session.send(b"I", b"x" * 8192)
            goodbye(session)
            self.assertLess(time.monotonic() - started, 3)
            self.assertTrue(wait_until(lambda: not alive(pid)))
        self.assertIn("agy is not reading", self.read_log())

    def test_detached_children_end_with_the_session(self):
        session = Session(self.port)
        session.until(".")
        session.output = b""
        session.send(b"I", b"detach\n")
        child = session.pid()
        self.assertTrue(alive(child))
        own_cgroup = Path(f"/proc/{self.bridge.pid}/cgroup").read_text()
        if Path(f"/proc/{child}/cgroup").read_text() == own_cgroup:
            os.kill(child, 9)
            self.skipTest("no delegated cgroup, see the header of this file")
        session.send(b"K")
        self.assertTrue(wait_until(lambda: not alive(child)))
        self.assertTrue(wait_until(lambda: "Session ended" in self.read_log()))

    def test_mcp_config_keeps_other_servers_and_is_private(self):
        self.config.parent.mkdir(parents=True)
        self.config.write_text('{"mcpServers": {"mine": {"command": "x"}}, "other": 1}')
        Session(self.port).until(".")
        data = json.loads(self.config.read_text())
        self.assertEqual(({"command": "x"}, 1), (data["mcpServers"]["mine"], data["other"]))
        self.assertIn("--mcp-stdio", data["mcpServers"]["minecraft"]["args"])
        self.assertEqual(0o600, stat.S_IMODE(self.config.stat().st_mode))

    def test_broken_mcp_config_is_never_overwritten(self):
        self.config.parent.mkdir(parents=True)
        broken = '{"mcpServers": {"mine": {"command": "x"},}}'
        self.config.write_text(broken)
        self.assertIn("is broken", Session(self.port).until("READY"))
        self.assertEqual(broken, self.config.read_text())

    def test_relay_names_the_player_and_reports_an_unreachable_server(self):
        seen = []
        size = 1

        class Mod(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                seen.append((self.headers["X-Agy-Player"], self.headers["Authorization"]))
                body = json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": "✓" * size}).encode() if "id" in request else b""
                self.send_response(200 if body else 202)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        mod = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Mod)
        self.addCleanup(mod.server_close)
        threading.Thread(target=mod.serve_forever, daemon=True).start()
        self.addCleanup(mod.shutdown)

        def relay(url: str) -> list[dict]:
            Session(self.port, mcpUrl=url).until(".")
            lines = '{"jsonrpc":"2.0","method":"notifications/initialized"}\n{"jsonrpc":"2.0","id":7,"method":"x"}\n'
            result = subprocess.run([sys.executable, str(BRIDGE), "--mcp-stdio"], input=lines, text=True, encoding="utf-8",
                                    capture_output=True, timeout=20,
                                    env={**os.environ, "HOME": str(self.home), "AGY_MC_PLAYER": "Alice"})
            return [json.loads(line) for line in result.stdout.splitlines()]

        self.assertEqual([{"jsonrpc": "2.0", "id": 7, "result": "✓"}], relay(f"http://127.0.0.1:{mod.server_port}/mcp"))
        self.assertEqual([("Alice", "Bearer t")] * 2, seen)
        size = 1_500_000  # more than the largest picture of capture_pov
        self.assertEqual(size, len(relay(f"http://127.0.0.1:{mod.server_port}/mcp")[0]["result"]))
        failed = relay(f"http://127.0.0.1:{free_port()}/mcp")
        self.assertEqual([7], [reply["id"] for reply in failed])
        self.assertIn("unreachable", failed[0]["error"]["message"])


if __name__ == "__main__":
    unittest.main(verbosity=2, warnings="ignore")
