#!/usr/bin/env python3
"""
USB SSD Backup Daemon for Android-DataBackup.

Runs on the laptop, automatically maintains `adb reverse tcp:<port> tcp:<port>`
over USB data cable, and stores/serves DataBackup archives directly on the
specified laptop SSD directory.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import struct
import subprocess
import tarfile
import threading
import time
from pathlib import Path
from typing import Optional


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("Client disconnected")
        buf.extend(chunk)
    return bytes(buf)


def recv_line(sock: socket.socket, reader_buf: bytearray) -> str:
    while True:
        idx = reader_buf.find(b"\n")
        if idx != -1:
            line = bytes(reader_buf[:idx]).decode("utf-8", errors="replace").rstrip("\r")
            del reader_buf[: idx + 1]
            return line
        chunk = sock.recv(4096)
        if not chunk:
            raise EOFError("Client disconnected")
        reader_buf.extend(chunk)


def send_json(sock: socket.socket, obj: dict) -> None:
    payload = (json.dumps(obj, separators=(",", ":")) + "\n").encode("utf-8")
    sock.sendall(payload)


def verify_archive(path: Path, compression: str) -> Optional[str]:
    """Verify archive integrity on the laptop CPU/SSD before committing."""
    comp = (compression or "").lower()
    if comp == "tar":
        try:
            with tarfile.open(path, "r:") as tf:
                for _ in tf:
                    pass
            return None
        except Exception as exc:
            return f"tar integrity check failed: {exc}"

    if comp in ("zstd", "lz4"):
        zstd_bin = shutil.which("zstd")
        if zstd_bin:
            proc = subprocess.run(
                [zstd_bin, "-t", "-q", str(path)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            if proc.returncode != 0:
                return f"zstd integrity check failed: {proc.stderr.strip() or proc.returncode}"
    return None


class UsbSsdServer:
    def __init__(self, root_dir: Path, token: str, host: str, port: int) -> None:
        self.root_dir = root_dir.resolve()
        self.root_dir.mkdir(parents=True, exist_ok=True)
        self.token = token
        self.host = host
        self.port = port

    def safe_resolve(self, rel_path: str) -> Path:
        cleaned = (rel_path or ".").replace("\\", "/").strip()
        if cleaned in ("", ".", "/"):
            return self.root_dir
        parts = [p for p in cleaned.split("/") if p not in ("", ".")]
        candidate = (self.root_dir.joinpath(*parts)).resolve()
        if candidate != self.root_dir and self.root_dir not in candidate.parents:
            raise ValueError(f"Path escapes backup root: {rel_path}")
        return candidate

    def handle_client(self, conn: socket.socket, addr: tuple[str, int]) -> None:
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        reader_buf = bytearray()
        authed = self.token == ""
        try:
            while True:
                line = recv_line(conn, reader_buf)
                if not line:
                    continue
                req = json.loads(line)
                op = req.get("op", "")

                if op == "AUTH":
                    client_token = req.get("token", "")
                    if self.token and client_token != self.token:
                        send_json(conn, {"ok": False, "error": "Invalid token"})
                        return
                    authed = True
                    send_json(conn, {"ok": True, "root": str(self.root_dir)})
                    continue

                if not authed:
                    send_json(conn, {"ok": False, "error": "Not authenticated"})
                    return

                if op == "PING":
                    send_json(conn, {"ok": True})

                elif op == "MKDIR":
                    target = self.safe_resolve(req["path"])
                    if req.get("recursive", False):
                        target.mkdir(parents=True, exist_ok=True)
                    else:
                        target.mkdir(exist_ok=True)
                    send_json(conn, {"ok": True})

                elif op == "RENAME":
                    src = self.safe_resolve(req["src"])
                    dst = self.safe_resolve(req["dst"])
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    os.replace(src, dst)
                    send_json(conn, {"ok": True})

                elif op == "DELETE":
                    target = self.safe_resolve(req["path"])
                    if target == self.root_dir:
                        raise ValueError("Refusing to delete backup root directory")
                    if target.exists():
                        if target.is_dir():
                            if req.get("recursive", False):
                                shutil.rmtree(target)
                            else:
                                target.rmdir()
                        else:
                            target.unlink()
                    send_json(conn, {"ok": True})

                elif op == "CLEAR_EMPTY":
                    target = self.safe_resolve(req["path"])
                    if target.is_dir():
                        for dirpath, _, _ in os.walk(target, topdown=False):
                            p = Path(dirpath)
                            if p == self.root_dir:
                                continue
                            try:
                                p.rmdir()
                            except OSError:
                                pass
                    send_json(conn, {"ok": True})

                elif op == "LIST":
                    target = self.safe_resolve(req["path"])
                    files = []
                    dirs = []
                    if target.is_dir():
                        for entry in os.scandir(target):
                            if entry.name.endswith(".part"):
                                continue
                            st = entry.stat()
                            item = {"name": entry.name, "time": int(st.st_mtime * 1000)}
                            if entry.is_dir():
                                dirs.append(item)
                            else:
                                files.append(item)
                    send_json(conn, {"ok": True, "files": files, "dirs": dirs})

                elif op == "WALK":
                    raw_path = req["path"].rstrip("/") or "."
                    target = self.safe_resolve(raw_path)
                    paths: list[str] = []
                    if target.is_file():
                        paths.append(raw_path)
                    elif target.is_dir():
                        for dirpath, _, filenames in os.walk(target):
                            for fn in filenames:
                                if fn.endswith(".part"):
                                    continue
                                full = Path(dirpath) / fn
                                rel = full.relative_to(target).as_posix()
                                paths.append(f"{raw_path}/{rel}")
                    send_json(conn, {"ok": True, "paths": paths})

                elif op == "EXISTS":
                    target = self.safe_resolve(req["path"])
                    send_json(conn, {"ok": True, "exists": target.exists()})

                elif op == "SIZE":
                    target = self.safe_resolve(req["path"])
                    total = 0
                    if target.is_file():
                        total = target.stat().st_size
                    elif target.is_dir():
                        for dirpath, _, filenames in os.walk(target):
                            for fn in filenames:
                                if fn.endswith(".part"):
                                    continue
                                total += (Path(dirpath) / fn).stat().st_size
                    send_json(conn, {"ok": True, "size": total})

                elif op == "PUT":
                    target = self.safe_resolve(req["path"])
                    verify = bool(req.get("verify", False))
                    compression = req.get("compression", "")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    part_path = target.with_name(target.name + ".part")
                    send_json(conn, {"ok": True})

                    def read_stream_exact(n: int) -> bytes:
                        if reader_buf:
                            take = min(n, len(reader_buf))
                            out = bytearray(reader_buf[:take])
                            del reader_buf[:take]
                            if take < n:
                                out.extend(recv_exact(conn, n - take))
                            return bytes(out)
                        return recv_exact(conn, n)

                    written = 0
                    try:
                        with open(part_path, "wb") as fh:
                            while True:
                                (chunk_len,) = struct.unpack(">I", read_stream_exact(4))
                                if chunk_len == 0:
                                    break
                                data = read_stream_exact(chunk_len)
                                fh.write(data)
                                written += chunk_len
                        (commit,) = struct.unpack("B", read_stream_exact(1))
                    except Exception:
                        part_path.unlink(missing_ok=True)
                        raise

                    if commit != 1:
                        part_path.unlink(missing_ok=True)
                        send_json(conn, {"ok": False, "error": "Upload aborted by client"})
                        continue

                    if verify:
                        err = verify_archive(part_path, compression)
                        if err:
                            part_path.unlink(missing_ok=True)
                            send_json(conn, {"ok": False, "error": err})
                            continue

                    os.replace(part_path, target)
                    print(f"[PUT] {req['path']} ({written} bytes)")
                    send_json(conn, {"ok": True, "bytes": written})

                elif op == "GET":
                    target = self.safe_resolve(req["path"])
                    if not target.is_file():
                        send_json(conn, {"ok": False, "error": f"File not found: {req['path']}"})
                        continue
                    file_size = target.stat().st_size
                    send_json(conn, {"ok": True, "size": file_size})
                    with open(target, "rb") as fh:
                        while True:
                            chunk = fh.read(64 * 1024)
                            if not chunk:
                                break
                            conn.sendall(struct.pack(">I", len(chunk)) + chunk)
                    conn.sendall(struct.pack(">I", 0))
                    print(f"[GET] {req['path']} ({file_size} bytes)")

                else:
                    send_json(conn, {"ok": False, "error": f"Unknown op: {op}"})

        except EOFError:
            pass
        except Exception as exc:
            try:
                send_json(conn, {"ok": False, "error": str(exc)})
            except Exception:
                pass
        finally:
            conn.close()

    def serve_forever(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(16)
        print(f"[USB SSD] Listening on {self.host}:{self.port}")
        print(f"[USB SSD] Backup directory: {self.root_dir}")
        while True:
            conn, addr = srv.accept()
            t = threading.Thread(target=self.handle_client, args=(conn, addr), daemon=True)
            t.start()


def adb_reverse_loop(port: int, stop_event: threading.Event) -> None:
    adb_bin = shutil.which("adb")
    if not adb_bin:
        print("[ADB] Warning: 'adb' not found in PATH; run 'adb reverse' manually.")
        return
    known_tunnels: dict[str, str] = {}
    rule = f"tcp:{port}"
    while not stop_event.is_set():
        try:
            proc = subprocess.run(
                [adb_bin, "devices", "-l"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=5,
            )
            current: dict[str, str] = {}
            for line in proc.stdout.splitlines()[1:]:
                parts = line.split()
                if len(parts) >= 2 and parts[1] == "device":
                    serial = parts[0]
                    transport = next((p for p in parts[2:] if p.startswith("transport_id:")), "")
                    current[serial] = transport

                    need_reverse = known_tunnels.get(serial) != transport
                    if not need_reverse:
                        chk = subprocess.run(
                            [adb_bin, "-s", serial, "reverse", "--list"],
                            stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE,
                            text=True,
                            timeout=5,
                        )
                        if chk.returncode != 0 or rule not in chk.stdout:
                            need_reverse = True

                    if need_reverse:
                        rev = subprocess.run(
                            [adb_bin, "-s", serial, "reverse", rule, rule],
                            stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE,
                            text=True,
                            timeout=5,
                        )
                        if rev.returncode == 0:
                            print(f"[ADB] Tunnel active on {serial} ({transport}): phone 127.0.0.1:{port} -> laptop 127.0.0.1:{port}")
                        else:
                            print(f"[ADB] Failed reverse on {serial}: {rev.stderr.strip()}")
            for removed in set(known_tunnels) - set(current):
                print(f"[ADB] Device disconnected: {removed}")
            known_tunnels = current
        except Exception as exc:
            print(f"[ADB] Watcher error: {exc}")
        stop_event.wait(2.0)


def main() -> None:
    parser = argparse.ArgumentParser(description="Android-DataBackup USB SSD Laptop Daemon")
    parser.add_argument("--dir", "-d", required=True, help="Target directory on laptop SSD for backups")
    parser.add_argument("--port", "-p", type=int, default=29481, help="TCP port (default: 29481)")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--token", "-t", default="", help="Optional auth token matching app setup")
    parser.add_argument("--no-adb", action="store_true", help="Disable automatic 'adb reverse' watcher")
    args = parser.parse_args()

    stop_event = threading.Event()
    if not args.no_adb:
        threading.Thread(target=adb_reverse_loop, args=(args.port, stop_event), daemon=True).start()

    server = UsbSsdServer(root_dir=Path(args.dir), token=args.token, host=args.host, port=args.port)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        stop_event.set()
        print("\n[USB SSD] Stopped.")


if __name__ == "__main__":
    main()
