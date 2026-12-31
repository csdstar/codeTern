#!/usr/bin/env python3
"""Measure history RPCs on disposable local App Servers, without real accounts or SSH.

The proxy handshake and initialize run before timing. Count WebSocket headers,
payloads and notifications, including partial frames. The imposed latency is
per RPC. Results exclude phone rendering, encryption and SSH/TCP overhead.
"""
import argparse
import contextlib
import http.server
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time
import uuid

from probe import Client


def encoded(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False)


def environment(directory):
    keep = {"PATH", "PATHEXT", "WINDIR", "COMSPEC", "SYSTEMROOT", "SYSTEMDRIVE", "TEMP", "TMP", "LANG", "LC_ALL"}
    env = {k: v for k, v in os.environ.items() if k.upper() in keep}
    env.update(CODEX_HOME=str(directory), USERPROFILE=str(directory), HOME=str(directory), RUST_LOG="warn")
    return env


def private_socket(directory):
    private = directory / "run"
    if os.name != "nt":
        private.mkdir(mode=0o700)
    else:
        # Codex checks the permissions of the socket parent. Apply an owner-only
        # ACL at creation, only to this new directory inside TemporaryDirectory.
        subprocess.run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-Command", r"""
            $ErrorActionPreference = 'Stop'
            $dir = [IO.DirectoryInfo]::new($env:CT_SOCKET_DIR)
            $acl = [Security.AccessControl.DirectorySecurity]::new()
            $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
            $acl.SetAccessRuleProtection($true, $false)
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
                $sid,'FullControl','ContainerInherit, ObjectInherit','None','Allow'))
            [IO.FileSystemAclExtensions]::Create($dir, $acl)
        """], cwd=directory, env=dict(environment(directory), CT_SOCKET_DIR=str(private)), check=True)
    return private / "test.sock"


class MeasuredClient(Client):
    def __init__(self, proxy, home, options):
        self.rx = self.tx = self.drop_after = 0
        self.options = options
        self.rate = 0
        super().__init__(proxy, cwd=home, env=environment(home), experimental=True)
        self.rx = self.tx = 0
        self.rate = options.kib_per_second * 1024

    def read_payload(self, size):
        self.rx += 2 + (8 if size >= 65536 else 2 if size >= 126 else 0)
        start = time.perf_counter()
        buf = bytearray()
        while len(buf) < size:
            count = min(size - len(buf), 4096)
            if self.drop_after:
                count = min(count, self.drop_after - len(buf))
                if count <= 0:
                    raise ConnectionError("simulated partial frame")
            part = self.proc.stdout.read(count)
            if not part:
                raise ConnectionError("proxy closed")
            buf.extend(part)
            self.rx += len(part)
            if self.rate:
                time.sleep(max(0, start + len(buf) / self.rate - time.perf_counter()))
        return bytes(buf)

    def write_frame(self, data):
        self.tx += len(data)
        if self.rate:
            time.sleep(self.options.latency_ms / 1000 + len(data) / self.rate)
        super().write_frame(data)

    def wait(self, predicate, timeout=120):
        return super().wait(predicate, timeout)


@contextlib.contextmanager
def server(directory, options):
    sock = private_socket(directory)
    proc = subprocess.Popen([options.codex, "app-server", "--listen", "unix://" + str(sock)],
                            cwd=directory, env=environment(directory), stdin=subprocess.DEVNULL,
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(200):
            if proc.poll() is not None:
                raise RuntimeError("test listener exited before startup")
            if sock.exists():
                break
            time.sleep(.05)
        else:
            raise TimeoutError("socket not created; choose a shorter --temp-root")

        def connect():
            proxy = [options.codex, "app-server", "proxy", "--sock", str(sock)]
            return contextlib.closing(MeasuredClient(proxy, directory, options))

        yield connect
    finally:
        # Never manage a shared daemon or target a process found by name.
        if proc.poll() is None:
            proc.terminate()
            proc.wait(timeout=15)


class LocalResponse(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        msg = dict(id="m1", type="message", role="assistant", status="completed",
                   content=[dict(type="output_text", text="Sample reply")])
        usage = dict(input_tokens=22345, output_tokens=50, total_tokens=22395)
        events = [
            dict(type="response.created", response=dict(id="r1")),
            dict(type="response.output_item.done", item=msg),
            dict(type="response.completed", response=dict(id="r1", status="completed", output=[msg], usage=usage)),
        ]
        body = "".join("data: " + encoded(event) + "\n\n" for event in events).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def template(home, options):
    home.mkdir()
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), LocalResponse) as mock:
        threading.Thread(target=mock.serve_forever, daemon=True).start()
        try:
            (home / "config.toml").write_text(f'''check_for_update_on_startup = false
model_provider = "local_fixture"
model = "gpt-5"
[model_providers.local_fixture]
name = "Local"
base_url = "http://127.0.0.1:{mock.server_port}/v1"
wire_api = "responses"
requires_openai_auth = false
[analytics]
enabled = false
''', encoding="utf8")
            with server(home, options) as connect, connect() as client:
                thread = client.request("thread/start", {"cwd": str(home)})["thread"]["id"]
                client.request("turn/start", dict(threadId=thread, input=[dict(type="text", text="Synthetic turn")]))
                done = client.wait(lambda event: event.get("method") == "turn/completed")
                assert done["params"]["turn"]["status"] == "completed"
        finally:
            mock.shutdown()
    path, = (home / "sessions").rglob("*.jsonl")
    return thread, path


def synthetic_rollout(seed, path, thread, dest, turns, size):
    """Replicate a single offline turn in a NEW home. No tool is ever run."""
    dest.mkdir()
    shutil.copyfile(seed / "config.toml", dest / "config.toml")
    replay = dest / path.relative_to(seed)
    replay.parent.mkdir(parents=True)
    meta, *events = (json.loads(line) for line in path.read_text(encoding="utf8").splitlines())
    meta["payload"]["cwd"] = str(dest)
    first_turn = events[0]["payload"]["turn_id"]
    first_user = next(e["payload"]["item"]["id"] for e in events
                      if e["payload"].get("item", {}).get("type") == "UserMessage")
    ids = []
    with replay.open("x", encoding="utf8") as out:
        out.write(encoded(meta) + "\n")
        ordinal = 0
        for i in range(turns):
            turn = str(uuid.uuid4())
            ids.append(turn)
            user = str(uuid.uuid4())
            for event in events:
                payload = event["payload"]
                if i and (event["type"] in ("world_state", "turn_context") or payload.get("role") == "developer"
                          or (payload.get("role") == "user" and "Synthetic turn" not in str(event))
                          or payload.get("type") == "thread_settings_applied"):
                    continue
                if payload.get("item", {}).get("type") == "AgentMessage":
                    for k in range(2):
                        item = dict(type="CommandExecution", id=f"cmd-{i}-{k}", command=["echo", "sample"],
                                    cwd=dest.as_uri(), parsed_cmd=[], source="agent", aggregated_output="z" * size,
                                    exit_code=0, status="completed")
                        cmd = dict(type="item_completed", thread_id=thread, turn_id=turn, item=item,
                                   started_at_ms=1798685985500, completed_at_ms=1798685985550)
                        ordinal += 1
                        out.write(encoded(dict(timestamp=event["timestamp"], ordinal=ordinal,
                                               type="event_msg", payload=cmd)) + "\n")
                ordinal += 1
                line = (encoded(dict(event, ordinal=ordinal)).replace(first_turn, turn).replace(first_user, user)
                        .replace('"m1"', f'"agent-{i}"').replace("Synthetic turn", f"Synthetic turn {i}")
                        .replace("Sample reply", f"Sample reply {i}"))
                out.write(line + "\n")
    return ids


def page(client, thread, view, limit, cursor=None):
    params = dict(threadId=thread, itemsView=view, sortDirection="desc", limit=limit)
    if cursor:
        params["cursor"] = cursor
    return client.request("thread/turns/list", params)


def check_history(client, thread, ids, head):
    """Walk all pages, including the transition to eight older turns per page."""
    actual = []
    result = head
    cursors = set()
    while True:
        actual.extend(turn["id"] for turn in result["data"])
        cursor = result.get("nextCursor")
        if not cursor:
            break
        assert cursor not in cursors
        cursors.add(cursor)
        result = page(client, thread, "summary", 8, cursor)
    assert actual == list(reversed(ids)), "out-of-order, duplicate or missing turns"
    items = client.request("thread/items/list", dict(threadId=thread, turnId=ids[-1], limit=12, sortDirection="asc"))
    commands = [row["item"] for row in items["data"] if row["item"]["type"] == "commandExecution"]
    assert len(commands) == 2 and all(cmd["aggregatedOutput"] for cmd in commands)
    return len(cursors) + 1


def measure(home, options, thread, ids, view, limit):
    lost = 0
    with server(home, options) as connect:
        for trial in ("first", "reopen", "disconnect", "recover"):
            with connect() as client:
                start = time.perf_counter()
                resumed = client.request("thread/resume", dict(threadId=thread, excludeTurns=True))["thread"]
                assert resumed["id"] == thread and resumed["turns"] == []
                if trial == "disconnect":
                    client.drop_after = 32768
                try:
                    head = page(client, thread, view, limit)
                except RuntimeError as error:
                    if trial != "disconnect" or "simulated partial frame" not in str(error):
                        raise
                    head = None
                elapsed = round(1000 * (time.perf_counter() - start))
                result = dict(turns=len(ids), view=view, trial=trial, readable=head is not None,
                              ms=elapsed, rx=client.rx, tx=client.tx)
                if head is not None:
                    assert [t["id"] for t in head["data"]] == ids[::-1][:limit]
                    assert head["data"][0]["items"][-1]["text"] == f"Sample reply {len(ids)-1}"
                if trial == "disconnect":
                    # Small frames can complete before the cutoff. Close this proxy either way.
                    lost = client.rx + client.tx
                elif trial == "recover":
                    result["including_disconnect_bytes"] = lost + client.rx + client.tx
                    if view == "summary":
                        client.rate = 0  # Correctness check is separate from head timings.
                        result["verified_pages"] = check_history(client, thread, ids, head)
                print(json.dumps(result), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--codex", required=True, help="Path to an existing native Codex CLI")
    parser.add_argument("--temp-root", type=Path, help="Parent for temporary homes (keep Unix socket paths short)")
    parser.add_argument("--turns", type=int, nargs="+", default=[2, 200])
    parser.add_argument("--output-kib", type=int, default=32, help="Size per command, two commands per turn")
    parser.add_argument("--kib-per-second", type=int, default=256)
    parser.add_argument("--latency-ms", type=int, default=150)
    options = parser.parse_args()
    executable = shutil.which(options.codex)
    if not executable or (os.name == "nt" and not executable.lower().endswith(".exe")):
        parser.error("supply a native executable, not a shell wrapper")
    options.codex = str(Path(executable).resolve())
    if min(options.turns) < 1 or min(options.output_kib, options.kib_per_second) < 1 or options.latency_ms < 0:
        parser.error("invalid test parameters")
    if max(options.turns) * options.output_kib > 128 * 1024:
        parser.error("fixture too large")
    if not __debug__:
        parser.error("assertions required")
    with tempfile.TemporaryDirectory(dir=options.temp_root, prefix="ct-") as directory:
        root = Path(directory).resolve()
        seed = root / "seed"
        thread, path = template(seed, options)
        for count, turns in enumerate(options.turns):
            base = root / f"{count}-base"
            ids = synthetic_rollout(seed, path, thread, base, turns, options.output_kib * 1024)
            for view, limit in [("full", 20), ("summary", 4)]:
                home = root / f"{count}-{view}"
                shutil.copytree(base, home)
                measure(home, options, thread, ids, view, limit)


if __name__ == "__main__":
    main()
