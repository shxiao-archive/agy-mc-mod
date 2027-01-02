#!/usr/bin/env python3
"""
Agy-MC PTY Bridge Server.

Runs under your personal Linux user when the Minecraft server runs under a separate
user (e.g. 'mc'). Supports per-player isolated workspaces and dynamic project switching.

With --mcp-stdio it instead acts as the MCP server agy launches: it relays each request to
the mod over HTTP, tagged with the player who owns the session (AGY_MC_PLAYER). agy reads
MCP servers only from one global file, so the environment is what tells sessions apart.

Protocol (length-prefixed binary frames over 127.0.0.1 TCP):
  Header: 1 byte type + 4 bytes big-endian uint32 payload length
  Client -> Bridge:
    'A' (0x41): Auth & spawn JSON:
        {"token","cols","rows","mcpUrl","mcpToken","extraArgs",
         "playerName","isolatePlayerWorkspaces","projectTarget"}
    'U' (0x55): Auth & trigger agy CLI update JSON:
        {"token"}
    'I' (0x49): Raw stdin bytes to PTY
    'R' (0x52): Resize: 4 bytes (uint16 cols, uint16 rows)
    'K' (0x4B): Kill / terminate PTY session
  Bridge -> Client:
    'O' (0x4F): Raw stdout/stderr bytes from PTY
    'E' (0x45): Session exited (4 bytes int32 exit code)
    'X' (0x58): Error message UTF-8
    'U' (0x55): Update result JSON:
        {"ok","updated","skipped","before","after","message"}
"""

import argparse
import fcntl
import hashlib
import json
import os
import pty
import re
import select
import shutil
import signal
import socket
import struct
import subprocess
import sys
import termios
import threading
import time
import urllib.request
import uuid
from pathlib import Path


MAX_PENDING_INPUT = 1024 * 1024
PLAYBOOK_FILE = Path(__file__).with_name("minecraft-playbook.md")
MCP_ENDPOINT_FILE = Path.home() / ".config" / "agy-mc-bridge" / "mcp-endpoint.json"
MCP_CONFIG_FILE = Path.home() / ".gemini" / "config" / "mcp_config.json"
MCP_CONFIG_LOCK = threading.Lock()

def log(message: str) -> None:
    print(f"[agy-mc-bridge] {message}", flush=True)


def recv_exact(conn: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError("Connection closed")
        buf.extend(chunk)
    return bytes(buf)


def send_frame(conn: socket.socket, lock: threading.Lock, frame_type: int, payload: bytes) -> None:
    header = struct.pack(">BI", frame_type, len(payload))
    with lock:
        conn.sendall(header + payload)


def set_pty_size(fd: int, cols: int, rows: int) -> None:
    cols = max(20, min(cols, 500))
    rows = max(5, min(rows, 200))
    winsize = struct.pack("HHHH", rows, cols, 0, 0)
    fcntl.ioctl(fd, termios.TIOCSWINSZ, winsize)


def sanitize_name(raw: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9_-]", "_", (raw or "").strip())
    return cleaned or "player"


def is_within(path: Path, root: Path) -> bool:
    try:
        path.resolve().relative_to(root.resolve())
        return True
    except ValueError:
        return False


def resolve_session_workspace(
    workspace_root: Path,
    allowed_roots: list[Path],
    player_name: str,
    isolate_players: bool,
    project_target: str,
) -> tuple[Path, bool]:
    """Returns the folder to run in and whether it belongs to the player (not a shared project)."""
    base = workspace_root / "players" / sanitize_name(player_name) if isolate_players else workspace_root
    target = (project_target or "").strip()

    if not target or target.lower() in ("default", "home"):
        chosen = base
    elif target.startswith("/") or target.startswith("~"):
        expanded = Path(os.path.expanduser(target)).resolve()
        if not any(is_within(expanded, root) for root in allowed_roots):
            raise ValueError(f"Project path is outside allowed roots: {expanded}")
        chosen = expanded
    else:
        if ".." in Path(target).parts or "\\" in target:
            raise ValueError(f"Invalid relative project path: {target}")
        chosen = (base / target).resolve()
        if not is_within(chosen, base):
            raise ValueError(f"Project path escapes player workspace: {target}")

    chosen.mkdir(parents=True, exist_ok=True)
    return chosen, is_within(chosen, base)


def write_private(path: Path, text: str) -> None:
    """Atomic, owner-only write, so a concurrently starting agy never reads half a file."""
    path = path.resolve()
    if path.exists() and path.read_text(encoding="utf-8") == text:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, path)


def sync_mcp_config(mcp_url: str, mcp_token: str) -> None:
    """Registers the relay in agy's global MCP config. Raises ValueError, changing nothing, if that file is broken."""
    with MCP_CONFIG_LOCK:
        write_private(MCP_ENDPOINT_FILE, json.dumps({"url": mcp_url, "token": mcp_token}))
        text = MCP_CONFIG_FILE.read_text(encoding="utf-8") if MCP_CONFIG_FILE.exists() else ""
        data = json.loads(text) if text.strip() else {}
        if not isinstance(data, dict) or not isinstance(data.setdefault("mcpServers", {}), dict):
            raise ValueError("mcpServers is not an object")
        data["mcpServers"]["minecraft"] = {
            "disabled": False,
            "command": sys.executable,
            "args": [os.path.abspath(__file__), "--mcp-stdio"],
            "timeoutSeconds": 60,
        }
        write_private(MCP_CONFIG_FILE, json.dumps(data, indent=2, ensure_ascii=False))


def write_playbook(workspace: Path) -> None:
    """
    agy only loads AGENTS.md / GEMINI.md from a workspace. The first line carries a hash of the rest, so that a newer playbook
    replaces an untouched one but never what somebody wrote. AgySessionManager does the same for local mode.
    """
    text = PLAYBOOK_FILE.read_text(encoding="utf-8")
    new = f"<!-- agy-playbook {hashlib.sha256(text.encode()).hexdigest()}: updated by itself until you edit it. Own rules can also go into GEMINI.md. -->\n{text}"
    target = workspace / "AGENTS.md"
    if target.exists():
        first, _, rest = target.read_text(encoding="utf-8").partition("\n")
        if first.startswith("<!-- generated by agy-mc-bridge;"):  # up to 3.0.0, which did not notice edits
            target.replace(workspace / "AGENTS.md.old")
        elif not first.startswith(f"<!-- agy-playbook {hashlib.sha256(rest.encode()).hexdigest()}:"):
            return
    target.write_text(new, encoding="utf-8")


def relay_mcp_stdio() -> None:
    stdout_lock = threading.Lock()

    def relay(line: str) -> None:
        request = json.loads(line)
        try:
            endpoint = json.loads(MCP_ENDPOINT_FILE.read_text(encoding="utf-8"))
            headers = {
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
                "Authorization": f"Bearer {endpoint['token']}",
                "X-Agy-Player": os.environ.get("AGY_MC_PLAYER", ""),
            }
            http = urllib.request.Request(endpoint["url"], line.encode("utf-8"), headers)
            with urllib.request.urlopen(http, timeout=65) as response:
                reply = response.read().decode("utf-8")
        except Exception as exc:
            if "id" not in request:
                return
            error = {"code": -32000, "message": f"Minecraft server MCP is unreachable: {exc}"}
            reply = json.dumps({"jsonrpc": "2.0", "id": request["id"], "error": error})
        if reply:
            with stdout_lock:
                print(reply, flush=True)

    # One thread per request: a 45 s walk_to must not hold up the calls after it.
    threads = []
    for line in sys.stdin:
        if line.strip():
            threads.append(threading.Thread(target=relay, args=(line,), daemon=True))
            threads[-1].start()
    for thread in threads:
        thread.join(timeout=5)


def create_session_cgroup() -> Path | None:
    """A cgroup per session also catches children that detached (setsid) or run via sudo. Needs Delegate=yes."""
    try:
        own = Path("/proc/self/cgroup").read_text().split("::", 1)[1].strip()
        cgroup = Path("/sys/fs/cgroup") / own.lstrip("/") / f"session-{uuid.uuid4().hex[:8]}"
        cgroup.mkdir()
        return cgroup
    except (OSError, IndexError):
        return None


def end_session_processes(proc: subprocess.Popen, cgroup: Path | None) -> None:
    if proc.poll() is None:
        try:
            os.killpg(proc.pid, signal.SIGTERM)
            proc.wait(timeout=2)
        except (OSError, subprocess.TimeoutExpired):
            pass
    try:
        if cgroup is not None:
            (cgroup / "cgroup.kill").write_text("1")
        os.killpg(proc.pid, signal.SIGKILL)
    except OSError:
        pass
    proc.wait(timeout=5)
    for _ in range(20 if cgroup is not None else 0):
        try:
            cgroup.rmdir()
            break
        except OSError:
            time.sleep(0.1)


def first_non_empty_line(text: str) -> str:
    for line in (text or "").splitlines():
        stripped = line.strip()
        if stripped:
            return stripped
    return ""


def summarize_output(text: str, limit: int = 240) -> str:
    line = first_non_empty_line(text)
    return line if len(line) <= limit else line[:limit] + "..."


class AgyUpdater:
    """Runs `agy update` on startup and on a schedule, deferring while PTY sessions are active."""

    def __init__(
        self,
        agy_bin: str,
        enabled: bool = True,
        interval_hours: float = 6.0,
        timeout_seconds: float = 120.0,
    ) -> None:
        self.agy_bin = agy_bin
        self.enabled = enabled
        self.interval_seconds = max(0.0, float(interval_hours) * 3600.0)
        self.timeout_seconds = max(1.0, float(timeout_seconds))
        self._state_lock = threading.Lock()
        self._update_lock = threading.Lock()
        self._active_sessions = 0
        self._pending_auto = False
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if not self.enabled or self._thread is not None:
            return
        self._thread = threading.Thread(target=self._loop, name="agy-auto-update", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._wake.set()

    def session_started(self) -> None:
        with self._state_lock:
            self._active_sessions += 1

    def session_ended(self) -> None:
        wake = False
        with self._state_lock:
            self._active_sessions = max(0, self._active_sessions - 1)
            if self._active_sessions == 0 and self._pending_auto:
                wake = True
        if wake:
            self._wake.set()

    def _loop(self) -> None:
        while not self._stop.is_set():
            self.run_update(automatic=True)
            if self.interval_seconds <= 0:
                with self._state_lock:
                    if not self._pending_auto:
                        return
                self._wake.wait()
                self._wake.clear()
                continue
            deadline = time.monotonic() + self.interval_seconds
            while not self._stop.is_set():
                with self._state_lock:
                    retry_now = self._pending_auto and self._active_sessions == 0
                if retry_now:
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                self._wake.wait(timeout=remaining)
                self._wake.clear()

    def run_update(self, automatic: bool = False) -> dict:
        if automatic:
            with self._state_lock:
                if self._active_sessions > 0:
                    self._pending_auto = True
                    active = self._active_sessions
                    log(f"[auto-update] Deferred agy CLI update while {active} session(s) are active")
                    return {
                        "ok": True,
                        "updated": False,
                        "skipped": True,
                        "before": "",
                        "after": "",
                        "message": "Deferred while sessions are active.",
                    }
        if not self._update_lock.acquire(blocking=False):
            return {
                "ok": True,
                "updated": False,
                "skipped": True,
                "before": "",
                "after": "",
                "message": "agy CLI 更新正在进行中，请稍候。",
            }
        try:
            with self._state_lock:
                self._pending_auto = False
            result = self._execute_update()
            prefix = "[auto-update]" if automatic else "[update]"
            if not result["ok"]:
                log(f"{prefix} agy CLI update failed: {result['message']}")
            else:
                log(f"{prefix} {result['message']}")
            return result
        finally:
            self._update_lock.release()

    def _execute_update(self) -> dict:
        resolved = shutil.which(self.agy_bin) or os.path.expanduser(self.agy_bin)
        if not resolved or not os.path.exists(resolved):
            return {
                "ok": False,
                "updated": False,
                "skipped": False,
                "before": "",
                "after": "",
                "message": f"Cannot find agy binary: {self.agy_bin}",
            }

        before = self._read_version(resolved)
        code, output, timed_out, err = self._run_cmd([resolved, "update"], self.timeout_seconds)
        if timed_out:
            return {
                "ok": False,
                "updated": False,
                "skipped": False,
                "before": before,
                "after": "",
                "message": f"agy update timed out after {self.timeout_seconds:.0f}s",
            }
        if err is not None:
            return {
                "ok": False,
                "updated": False,
                "skipped": False,
                "before": before,
                "after": "",
                "message": f"Failed to run '{resolved} update': {err}",
            }
        if code != 0:
            detail = summarize_output(output)
            msg = f"agy update exited with code {code}" + (f": {detail}" if detail else "")
            return {
                "ok": False,
                "updated": False,
                "skipped": False,
                "before": before,
                "after": "",
                "message": msg,
            }

        after = self._read_version(resolved)
        updated = bool(before and after and before != after)
        if updated:
            msg = f"Updated agy CLI: {before} -> {after}"
        elif after:
            msg = f"agy CLI is up to date ({after})"
        else:
            detail = summarize_output(output)
            msg = detail or "agy update completed"
        return {
            "ok": True,
            "updated": updated,
            "skipped": False,
            "before": before,
            "after": after,
            "message": msg,
        }

    def _read_version(self, resolved: str) -> str:
        code, output, timed_out, err = self._run_cmd([resolved, "--version"], min(10.0, self.timeout_seconds))
        if timed_out or err is not None or code != 0:
            return ""
        return first_non_empty_line(output)

    @staticmethod
    def _run_cmd(cmd: list[str], timeout: float) -> tuple[int, str, bool, str | None]:
        proc = None
        try:
            proc = subprocess.Popen(
                cmd,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                start_new_session=True,
                close_fds=True,
            )
            out, _ = proc.communicate(timeout=timeout)
            return proc.returncode, out or "", False, None
        except subprocess.TimeoutExpired:
            if proc is not None:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                    proc.wait(timeout=2)
                except (OSError, subprocess.TimeoutExpired):
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except OSError:
                        pass
                    try:
                        proc.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        pass
            return -1, "", True, None
        except OSError as exc:
            return -1, "", False, str(exc)


def handle_client(
    conn: socket.socket,
    expected_token: str,
    agy_bin: str,
    workspace_root: Path,
    allowed_roots: list[Path],
    default_extra_args: list[str],
    updater: AgyUpdater,
) -> None:
    send_lock = threading.Lock()
    master_fd = None
    proc = None
    cgroup = None
    reader = None
    session = ""
    session_counted = False
    started = time.monotonic()
    conn.settimeout(10)
    try:
        frame_type, length = struct.unpack(">BI", recv_exact(conn, 5))
        if frame_type not in (ord("A"), ord("U")) or length > 65536:
            send_frame(conn, send_lock, ord("X"), b"Invalid handshake frame")
            return
        hello = json.loads(recv_exact(conn, length).decode("utf-8"))
        if expected_token and hello.get("token") != expected_token:
            log("Rejected a connection: bridgeToken mismatch")
            send_frame(conn, send_lock, ord("X"), b"Authentication failed: bridgeToken mismatch")
            return
        conn.settimeout(None)

        if frame_type == ord("U"):
            result = updater.run_update(automatic=False)
            send_frame(conn, send_lock, ord("U"), json.dumps(result, ensure_ascii=False).encode("utf-8"))
            return

        cols = int(hello.get("cols", 110))
        rows = int(hello.get("rows", 30))
        mcp_url = str(hello.get("mcpUrl", "") or "")
        mcp_token = str(hello.get("mcpToken", "") or "")
        extra_args = list(default_extra_args)
        for a in hello.get("extraArgs", []):
            sa = str(a)
            if sa and sa not in extra_args:
                extra_args.append(sa)
        player_name = str(hello.get("playerName", "player") or "player")
        isolate_players = bool(hello.get("isolatePlayerWorkspaces", True))
        project_target = str(hello.get("projectTarget", "") or "")

        session_cwd, player_owned = resolve_session_workspace(
            workspace_root=workspace_root,
            allowed_roots=allowed_roots,
            player_name=player_name,
            isolate_players=isolate_players,
            project_target=project_target,
        )
        if player_owned:
            try:
                write_playbook(session_cwd)
            except (OSError, ValueError) as exc:  # not UTF-8, so somebody else wrote it
                log(f"Could not write the playbook: {exc}")
        if mcp_url:
            try:
                sync_mcp_config(mcp_url, mcp_token)
            except (OSError, ValueError) as exc:
                log(f"Left {MCP_CONFIG_FILE} unchanged, it cannot be updated: {exc}")
                warning = f"[agy-mc] {MCP_CONFIG_FILE} is broken, Minecraft tools may be missing: {exc}\r\n"
                send_frame(conn, send_lock, ord("O"), warning.encode("utf-8"))

        resolved_agy = shutil.which(agy_bin) or os.path.expanduser(agy_bin)
        if not os.path.exists(resolved_agy):
            send_frame(
                conn,
                send_lock,
                ord("X"),
                f"Cannot find agy binary: {agy_bin}".encode("utf-8"),
            )
            return

        master_fd, slave_fd = pty.openpty()
        set_pty_size(master_fd, cols, rows)
        os.set_blocking(master_fd, False)

        env = os.environ.copy()
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["COLUMNS"] = str(cols)
        env["LINES"] = str(rows)
        env["AGY_MC_PLAYER"] = player_name

        cmd = [resolved_agy] + extra_args
        cgroup = create_session_cgroup()
        if cgroup is not None:
            join = 'echo 0 > "$0/cgroup.procs"; exec "$@"'
            cmd = ["/bin/sh", "-c", join, str(cgroup)] + cmd
        updater.session_started()
        session_counted = True
        proc = subprocess.Popen(
            cmd,
            stdin=slave_fd,
            stdout=slave_fd,
            stderr=slave_fd,
            cwd=str(session_cwd),
            env=env,
            start_new_session=True,
            close_fds=True,
        )
        os.close(slave_fd)
        session = f"player={sanitize_name(player_name)} pid={proc.pid} cwd={str(session_cwd)!r}"
        log(f"Session started: {session}")

        def pump_pty_to_socket() -> None:
            try:
                while True:
                    rlist, _, _ = select.select([master_fd], [], [], 0.25)
                    if master_fd in rlist:
                        try:
                            data = os.read(master_fd, 4096)
                        except BlockingIOError:
                            continue
                        except OSError:
                            break
                        if not data:
                            break
                        send_frame(conn, send_lock, ord("O"), data)
                    elif proc.poll() is not None:
                        break
            except Exception:
                pass
            finally:
                try:
                    code = proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    code = -1
                try:
                    send_frame(conn, send_lock, ord("E"), struct.pack(">i", code))
                    # Wake the input loop: the session is over even if the client keeps its socket open.
                    conn.shutdown(socket.SHUT_RD)
                except Exception:
                    pass

        reader = threading.Thread(target=pump_pty_to_socket, daemon=True)
        reader.start()

        pending = bytearray()
        while True:
            # Never block on the PTY: with a hung agy we must still notice a kill or a disconnect.
            readable, writable, _ = select.select([conn], [master_fd] if pending else [], [])
            if writable:
                try:
                    del pending[:os.write(master_fd, pending[:4096])]
                except BlockingIOError:
                    time.sleep(0.02)
                except OSError:
                    pending.clear()
            if not readable:
                continue
            hdr = recv_exact(conn, 5)
            ftype, flen = struct.unpack(">BI", hdr)
            payload = recv_exact(conn, flen) if flen > 0 else b""
            if ftype == ord("I"):
                if len(pending) + len(payload) <= MAX_PENDING_INPUT:
                    pending += payload
                else:
                    log(f"Dropped {len(payload)} bytes of input, agy is not reading: {session}")
            elif ftype == ord("R") and len(payload) == 4:
                new_cols, new_rows = struct.unpack(">HH", payload)
                set_pty_size(master_fd, new_cols, new_rows)
                if proc.poll() is None:
                    try:
                        os.killpg(proc.pid, signal.SIGWINCH)
                    except OSError:
                        pass
            elif ftype == ord("K"):
                break
    except EOFError:
        pass
    except Exception as exc:
        log(f"Session failed: {session or 'before start'}: {exc}")
        try:
            send_frame(conn, send_lock, ord("X"), f"Bridge error: {exc}".encode("utf-8"))
        except Exception:
            pass
    finally:
        if proc is not None:
            exited = proc.poll()
            try:
                end_session_processes(proc, cgroup)
            except Exception as exc:
                log(f"Could not end every process: {session}: {exc}")
            if reader is not None:
                reader.join(timeout=5)
            how = f"agy exited with code {exited}" if exited is not None else "closed by the game"
            log(f"Session ended after {time.monotonic() - started:.0f}s ({how}): {session}")
        if session_counted:
            updater.session_ended()
        if master_fd is not None:
            try:
                os.close(master_fd)
            except OSError:
                pass
        try:
            conn.close()
        except OSError:
            pass


def main() -> None:
    parser = argparse.ArgumentParser(description="Agy-MC PTY Bridge Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=25581)
    parser.add_argument(
        "--token",
        default=os.environ.get("AGY_MC_BRIDGE_TOKEN", ""),
        help="bridgeToken from config/agy-terminal.json (or set AGY_MC_BRIDGE_TOKEN)",
    )
    parser.add_argument(
        "--agy",
        default=os.path.expanduser("~/.local/bin/agy"),
        help="Path to agy executable",
    )
    parser.add_argument(
        "--workspace",
        default=os.path.expanduser("~/agy-mc-workspace"),
        help="Base directory for agy sessions (players get isolated subdirectories here)",
    )
    parser.add_argument(
        "--allowed-root",
        action="append",
        default=[],
        help="Allowed root directory for switching to absolute project paths (repeatable)",
    )
    parser.add_argument(
        "--extra-arg",
        action="append",
        default=[],
        help="Extra CLI flag passed to agy by default (repeatable)",
    )
    parser.add_argument(
        "--auto-update",
        action=argparse.BooleanOptionalAction,
        default=os.environ.get("AGY_MC_AUTO_UPDATE", "1").lower() not in ("0", "false", "no"),
        help="Automatically run `agy update` on startup and periodically when idle (default: enabled)",
    )
    parser.add_argument(
        "--update-interval-hours",
        type=float,
        default=6.0,
        help="Hours between background `agy update` checks (0 = startup only)",
    )
    parser.add_argument(
        "--update-timeout",
        type=float,
        default=120.0,
        help="Timeout in seconds for a single `agy update` run",
    )
    parser.add_argument("--mcp-stdio", action="store_true", help="Run as the MCP relay agy launches")
    args = parser.parse_args()
    if args.mcp_stdio:
        relay_mcp_stdio()
        return

    workspace_root = Path(os.path.expanduser(args.workspace)).resolve()
    workspace_root.mkdir(parents=True, exist_ok=True)

    allowed_roots = [workspace_root]
    if args.allowed_root:
        for r in args.allowed_root:
            allowed_roots.append(Path(os.path.expanduser(r)).resolve())
    else:
        allowed_roots.append(Path.home().resolve())

    updater = AgyUpdater(
        agy_bin=args.agy,
        enabled=args.auto_update,
        interval_hours=args.update_interval_hours,
        timeout_seconds=args.update_timeout,
    )
    updater.start()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port))
    srv.listen(16)
    print(
        f"[agy-mc-bridge] Listening on {args.host}:{args.port} "
        f"(agy={args.agy}, auto_update={args.auto_update}, interval_h={args.update_interval_hours:g}, "
        f"workspace={workspace_root}, allowed_roots={[str(r) for r in allowed_roots]})",
        flush=True,
    )

    try:
        while True:
            conn, _ = srv.accept()
            t = threading.Thread(
                target=handle_client,
                args=(conn, args.token, args.agy, workspace_root, allowed_roots, list(args.extra_arg), updater),
                daemon=True,
            )
            t.start()
    except KeyboardInterrupt:
        print("\n[agy-mc-bridge] Shutting down.", flush=True)
    finally:
        updater.stop()
        srv.close()


if __name__ == "__main__":
    main()
