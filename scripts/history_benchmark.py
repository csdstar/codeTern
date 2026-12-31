#!/usr/bin/env python3
"""Measure history RPCs on disposable local App Servers, without real accounts or SSH.

The proxy handshake and initialize run before timing. Count WebSocket headers,
payloads and notifications at the reader, including partial frames. Interrupt
the test client's own proxy after 1 KiB of the requested history response.
The imposed latency is per RPC. Results exclude phone rendering, SSH/TCP,
OS buffers and the separate untimed full-history correctness check.
--loopback substitutes a private authenticated WebSocket for the Unix proxy.
"""
import argparse
import contextlib
import hashlib
import http.server
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
import threading
import time
from types import SimpleNamespace
import uuid

from probe import Client


CUT_BYTES = 1024
CUT_MESSAGE = "test proxy disconnected within history response"


class SafeParser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, '{"ok":false,"arguments":false}\n')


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
        """], cwd=directory, env=dict(environment(directory), CT_SOCKET_DIR=str(private)), check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return private / "test.sock"


class MeasuredClient(Client):
    def __init__(self, proxy, home, options):
        self.rx = self.tx = 0
        self.target = self.interrupted = None
        self.options = options
        self.rate = 0
        self._connect(proxy, home)
        self.rx = self.tx = 0
        self.rate = options.kib_per_second * 1024

    def _connect(self, proxy, home):
        super().__init__(proxy, cwd=home, env=environment(home), experimental=True)

    def _cut_connection(self):
        self.proc.terminate()
        self.proc.wait(timeout=5)
        assert self.proc.poll() is not None
        return {"proxy_closed": True}

    def _read(self):
        # The handshake is complete. Prevent BufferedReader from prefetching the
        # rest of a small response while reading its two-byte WebSocket header.
        self.proc.stdout = io.BufferedReader(self.proc.stdout.detach(), buffer_size=1)
        super()._read()

    def interrupt_next_page(self, first_turn):
        # A pending notification (e.g. thread/status/changed) must not count as
        # network failure during history. Match both the RPC and the expected row.
        assert self.target is None and self.interrupted is None
        self.target = (b'{"id":' + str(self.next_id + 1).encode() + b',"result":{"data":[',
                       b'"id":' + encoded(first_turn).encode())

    def read_payload(self, size):
        self.rx += 2 + (8 if size >= 65536 else 2 if size >= 126 else 0)
        start = time.perf_counter()
        buf = bytearray()
        boundary = min(CUT_BYTES, size - 1) if self.target and size > 1 else 0
        while len(buf) < size:
            count = min(size - len(buf), 4096)
            if boundary:
                count = min(count, boundary - len(buf))
            part = self.proc.stdout.read(count)
            if not part:
                raise ConnectionError("proxy closed")
            buf.extend(part)
            self.rx += len(part)
            if self.rate:
                time.sleep(max(0, start + len(buf) / self.rate - time.perf_counter()))
            if len(buf) == boundary:
                prefix, turn = self.target
                if buf.startswith(prefix) and turn in buf:
                    # Close only this client. The App Server stays running.
                    self.interrupted = dict(cut_bytes=boundary, frame_bytes=size, **self._cut_connection())
                    raise ConnectionError(CUT_MESSAGE)
                boundary = 0
        return bytes(buf)

    def write_frame(self, data):
        self.tx += len(data)
        if self.rate:
            time.sleep(self.options.latency_ms / 1000 + len(data) / self.rate)
        super().write_frame(data)

    def wait(self, predicate, timeout=120):
        return super().wait(predicate, timeout)


class LoopbackClient(MeasuredClient):
    def _connect(self, listener, home):
        port, token = listener
        self.proc = SimpleNamespace()
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        try:
            self.proc.stdin = self.sock.makefile("wb")
            self.proc.stdout = self.sock.makefile("rb")
            self._open_websocket(experimental=True, capability=token)
            self.sock.settimeout(120)
        except BaseException:
            self.close()
            raise

    def _cut_connection(self):
        self.close()
        assert self.sock.fileno() == -1
        return {"socket_closed": True}

    def close(self):
        if self.sock.fileno() == -1:
            return
        with contextlib.suppress(OSError):
            self.sock.shutdown(socket.SHUT_RDWR)
        self.sock.close()
        for stream in vars(self.proc).values():
            with contextlib.suppress(OSError):
                stream.close()
        if hasattr(self, "reader") and self.reader is not threading.current_thread():
            self.reader.join(timeout=3)


def listener_port(line):
    # Only the port is variable. Never follow links, paths or remote addresses.
    match = re.fullmatch(rb"listening on: ws://127\.0\.0\.1:([1-9][0-9]{0,4})", line.strip())
    if match and int(match[1]) <= 65535:
        return int(match[1])
    return None


def await_listener(proc):
    ready = threading.Event()
    port = None

    def drain():
        nonlocal port
        try:
            for line in proc.stdout:
                if port is None:
                    port = listener_port(line)
                    if port:
                        ready.set()
        finally:
            ready.set()

    # Discard all remaining diagnostics to keep the pipe draining without logging private data.
    threading.Thread(target=drain, daemon=True).start()
    if not ready.wait(10) or port is None or proc.poll() is not None:
        raise RuntimeError("Local WebSocket listener did not start")
    return port


@contextlib.contextmanager
def server(directory, options):
    loopback = getattr(options, "loopback", False)
    if loopback:
        # Let the OS choose an unused port at bind time. Only a digest goes in argv.
        token = secrets.token_hex(32)
        args = ["--listen", "ws://127.0.0.1:0", "--ws-auth", "capability-token",
                "--ws-token-sha256", hashlib.sha256(token.encode()).hexdigest()]
    else:
        sock = private_socket(directory)
        args = ["--listen", "unix://" + str(sock)]
    proc = subprocess.Popen([options.codex, "app-server", *args],
                            cwd=directory, env=environment(directory), stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE if loopback else subprocess.DEVNULL,
                            stderr=subprocess.STDOUT if loopback else subprocess.DEVNULL)
    try:
        if loopback:
            port = await_listener(proc)

            def connect_local():
                if proc.poll() is not None:
                    raise RuntimeError("Local WebSocket listener stopped")
                return contextlib.closing(LoopbackClient((port, token), directory, options))

            yield connect_local
            return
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
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        if loopback:
            proc.stdout.close()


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
            # The disposable seed has no project documents or plugins. On restricted
            # hosts the optional project scanner itself may not be available.
            scan = "project_doc_max_bytes = 0\n" if getattr(options, "loopback", False) else ""
            plugins = "[features]\nplugins = false\n" if scan else ""
            (home / "config.toml").write_text(scan + f'''check_for_update_on_startup = false
model_provider = "local_fixture"
model = "gpt-5"
[model_providers.local_fixture]
name = "Local"
base_url = "http://127.0.0.1:{mock.server_port}/v1"
wire_api = "responses"
requires_openai_auth = false
[analytics]
enabled = false
''' + plugins, encoding="utf8")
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


def attach(client, thread):
    for attempt in range(2):
        try:
            response = client.request("thread/resume", dict(threadId=thread, excludeTurns=True))
        except RuntimeError as error:
            if attempt or str(error) != "thread/resume: {'code': -32601, 'message': 'list_turns is not supported yet'}":
                raise
            time.sleep(.3)
            continue
        assert response["thread"]["id"] == thread and not response["thread"]["turns"]
        return response


def page(client, thread, view, limit, cursor=None):
    params = dict(threadId=thread, itemsView=view, sortDirection="desc", limit=limit)
    if cursor:
        params["cursor"] = cursor
    return client.request("thread/turns/list", params)


def projection(result):
    """Compare the complete user/reply pairs, not optional asynchronously extracted metadata."""
    rows = []
    for turn in result["data"]:
        user, reply = [item for item in turn["items"] if item["type"] in ("userMessage", "agentMessage")]
        assert user["type"] == "userMessage" and reply["type"] == "agentMessage"
        rows.append((turn["id"], turn["status"], user["id"], user["content"], reply["id"], reply["text"]))
    return rows


def check_history(client, thread, ids, view, loaded, output_bytes):
    """Walk every cursor from the newly validated head. Do not retain large outputs."""
    actual, seen = [], set()
    expected_output = "z" * output_bytes
    count = 0
    result = loaded[0]
    while True:
        rows = projection(result)
        assert rows and all(row["itemsView"] == view for row in result["data"])
        for row, message in zip(result["data"], rows):
            i = len(ids) - len(actual) - 1
            assert i >= 0 and message[0] == ids[i] and message[1] == "completed"
            assert message[-1] == f"Sample reply {i}"
            assert [item.get("text") for item in message[3]] == [f"Synthetic turn {i}"]
            if view == "full":
                calls = [item for item in row["items"] if item["type"] == "commandExecution"]
                assert [item["id"] for item in calls] == [f"cmd-{i}-0", f"cmd-{i}-1"]
                assert all(call["aggregatedOutput"] == expected_output for call in calls)
            actual.append(message)
        count += 1
        cursor = result.get("nextCursor")
        if not cursor:
            break
        assert cursor not in seen and len(actual) < len(ids)
        seen.add(cursor)
        result = loaded[count] if count < len(loaded) else page(client, thread, view, 8 if view == "summary" else 20, cursor)
    assert len(actual) == len(ids) and count >= len(loaded)
    if view == "summary":
        items = client.request("thread/items/list", dict(threadId=thread, turnId=ids[-1], limit=12, sortDirection="asc"))
        calls = [row["item"] for row in items["data"] if row["item"]["type"] == "commandExecution"]
        assert len(calls) == 2 and all(call["aggregatedOutput"] == expected_output for call in calls)
    return actual, count


def interrupt_page(client, thread, view, limit, first_turn, cursor=None):
    client.interrupt_next_page(first_turn)
    try:
        page(client, thread, view, limit, cursor)
    except RuntimeError as error:
        if str(error) != CUT_MESSAGE or not client.interrupted:
            raise
        return client.interrupted
    raise AssertionError("History completed without interrupting the intended response")


def measure(home, options, thread, ids, view, limit, reference=None):
    """First four rows concern opening. The optional last two concern scrolling back."""
    older_limit = 8 if view == "summary" else 20
    retained = None
    lost = 0

    def metrics(client, trial, start, rx=0, tx=0):
        result = dict(turns=len(ids), view=view, trial=trial, readable=trial != "disconnect",
                      ms=round(1000 * (time.perf_counter() - start)), rx=client.rx - rx, tx=client.tx - tx)
        if getattr(options, "loopback", False):
            result["transport"] = "loopback"
        return result

    with server(home, options) as connect:
        for trial in ("first", "reopen", "disconnect", "recover", "older_recover"):
            with connect() as client:
                start = time.perf_counter()
                attach(client, thread)
                if trial == "disconnect":
                    interrupted = interrupt_page(client, thread, view, limit, ids[-1])
                    result = metrics(client, trial, start)
                    lost = result["rx"] + result["tx"]
                    print(encoded(dict(result, **interrupted)), flush=True)
                    continue
                head = page(client, thread, view, limit)
                loaded = [head]
                if trial == "older_recover":
                    # A small four-turn viewport is cheaper to revalidate directly than
                    # via two metadata reads. Never send the previous connection's cursor.
                    assert projection(head) == retained and head["nextCursor"]
                    loaded.append(page(client, thread, view, older_limit, head["nextCursor"]))
                result = metrics(client, trial, start)
                assert [row["id"] for row in head["data"]] == ids[::-1][:limit]
                assert head["data"][0]["items"][-1]["text"] == f"Sample reply {len(ids)-1}"
                assert bool(head.get("nextCursor")) == (len(ids) > limit)
                if trial in ("first", "reopen"):
                    print(encoded(result), flush=True)
                    continue
                result["including_disconnect_bytes"] = lost + result["rx"] + result["tx"]
                if trial == "recover" and head.get("nextCursor"):
                    print(encoded(result), flush=True)
                    retained = projection(head)
                    rx, tx, start = client.rx, client.tx, time.perf_counter()
                    interrupted = interrupt_page(client, thread, view, older_limit, ids[-1-limit], head["nextCursor"])
                    result = metrics(client, "older_disconnect", start, rx, tx)
                    lost = result["rx"] + result["tx"]
                    print(encoded(dict(result, retained_turns=len(retained), **interrupted)), flush=True)
                    continue
                if trial == "older_recover":
                    result.update(rechecked_turns=len(retained), older_turns=len(loaded[1]["data"]))
                # The remainder validates all IDs, ordering and payloads without
                # adding untimed transfers to the viewport metrics above.
                client.rate = 0
                rows, count = check_history(client, thread, ids, view, loaded, options.output_kib * 1024)
                if reference is not None:
                    assert rows == reference
                    result["matches_full"] = True
                print(encoded(dict(result, verified_pages=count, verified_turns=len(rows))), flush=True)
                return rows


def main():
    parser = SafeParser(description=__doc__)
    parser.add_argument("--codex", required=True, help="Path to an existing native Codex CLI")
    parser.add_argument("--loopback", action="store_true",
                        help="Use an isolated authenticated local WebSocket instead of a Unix socket")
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
    parent = (options.temp_root or Path(tempfile.gettempdir())).resolve(strict=True)
    with tempfile.TemporaryDirectory(dir=parent, prefix="ct-") as directory:
        root = Path(directory).resolve()
        assert root.parent == parent
        seed = root / "seed"
        thread, path = template(seed, options)
        for count, turns in enumerate(options.turns):
            base = root / f"{count}-base"
            ids = synthetic_rollout(seed, path, thread, base, turns, options.output_kib * 1024)
            reference = None
            for view, limit in [("full", 20), ("summary", 4)]:
                home = root / f"{count}-{view}"
                shutil.copytree(base, home)
                reference = measure(home, options, thread, ids, view, limit, reference)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Do not dump RPC errors, test paths, commands or session contents.
        trace, check = error.__traceback__, 0
        while trace:
            if trace.tb_frame.f_code.co_filename == __file__:
                check = trace.tb_lineno
            trace = trace.tb_next
        print(encoded(dict(ok=False, check=check, assertion=isinstance(error, AssertionError))))
        raise SystemExit(1)
