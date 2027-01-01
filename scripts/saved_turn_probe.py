#!/usr/bin/env python3
"""Verify saved progress under an active writer on two disposable stdio App Servers.

Eight synthetic turns use a loopback Responses fixture. The last turn pauses after
each of two fixed dynamic tool results. Only the writer starts work. No rollout
is edited, no commands are approved, and stdout contains aggregate checks only.
Use --early-stop to measure prompt availability after an immediate interruption
instead of starting the observer scenario.
"""
import contextlib
import http.server
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import time

from history_benchmark import LocalResponse, SafeParser, encoded, environment, page
from probe import Client


TOOL = "fixture_check"
OUTPUT = [dict(type="inputText", text="synthetic result")]


class Stdio(Client):
    """Reuse the probe's RPC matching and deferred event queue, without a shared daemon."""

    def __init__(self, executable, home, *, observer=False):
        self.events, self.next_id = queue.Queue(), 0
        self.allowed = {"initialize", "initialized"}
        self.proc = subprocess.Popen([executable, "app-server", "--listen", "stdio://"],
                                     cwd=home, env=environment(home), stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        try:
            self.request("initialize", dict(clientInfo=dict(name="saved_turn_probe", version="1"),
                                            capabilities=dict(experimentalApi=True)))
            self.send(dict(method="initialized", params={}))
            self.allowed = {"thread/resume"} if observer else {"thread/start", "turn/start", None}
        except BaseException:
            self.close()
            raise

    def _read(self):
        try:
            for line in self.proc.stdout:
                self.events.put(json.loads(line))
        except (ValueError, OSError):
            pass
        finally:
            self.events.put({"probeError": "stdio stopped"})

    def send(self, msg):
        method = msg.get("method")
        if method not in self.allowed:
            raise RuntimeError("unexpected request")
        if method == "thread/resume":
            self.allowed = {"thread/turns/list", "thread/items/list"}
        self.proc.stdin.write((encoded(msg) + "\n").encode())
        self.proc.stdin.flush()

    def close(self):
        try:
            super().close()
        finally:
            if self.proc.poll() is None:
                self.proc.kill()
                self.proc.wait(5)
            self.reader.join(2)
            self.proc.stdout.close()

    def expect_conflict(self, thread):
        self.next_id += 1
        self.send(dict(method="thread/resume", id=self.next_id, params=dict(threadId=thread, excludeTurns=True)))
        response = self.wait(lambda msg: "method" not in msg and msg.get("id") == self.next_id)
        error = response.get("error", {})
        assert "result" not in response and error.get("code") == -32600
        assert "already has an active writer" in error["message"]


class Model(LocalResponse):
    def do_POST(self):
        assert self.path.split("?")[0] == "/v1/responses"
        size = int(self.headers["Content-Length"])
        assert 0 < size <= 16 * 1024 * 1024
        self.rfile.read(size)
        if self.server.pause_response:
            self.server.pause_response.wait(30)
            return
        n = self.server.requests
        self.server.requests += 1
        assert n < 10
        # Arrival of the next model request proves Codex received the preceding tool result.
        if n in (8, 9):
            self.server.reached.put(n)
            if not self.server.release[n].wait(60):
                return
        if n in (7, 8):
            item = dict(id=f"fc_{n}", type="function_call", name=TOOL, arguments="{}",
                        call_id=f"call_{n}", status="completed")
        else:
            item = dict(id=f"m{n}", type="message", role="assistant", status="completed",
                        content=[dict(type="output_text", text=f"Reply {min(n, 7)}")])
        usage = dict(input_tokens=22345, output_tokens=50, total_tokens=22395)
        events = [dict(type="response.created", response=dict(id=f"r{n}")),
                  dict(type="response.output_item.done", item=item),
                  dict(type="response.completed", response=dict(id=f"r{n}", status="completed",
                                                                output=[item], usage=usage))]
        body = "".join("data: " + encoded(event) + "\n\n" for event in events).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


@contextlib.contextmanager
def model_server(*, pause=False):
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Model) as model:
        model.requests, model.reached = 0, queue.Queue()
        model.pause_response = threading.Event() if pause else None
        model.release = {i: threading.Event() for i in (8, 9)}
        # Never let an HTTP worker print requests or tracebacks to stderr.
        model.handle_error = lambda *_: model.reached.put(None)
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            yield model
        finally:
            if model.pause_response:
                model.pause_response.set()
            for gate in model.release.values():
                gate.set()
            model.shutdown()


@contextlib.contextmanager
def fixture(home, *, pause=False):
    assert not any(home.iterdir())
    with model_server(pause=pause) as model:
        (home / "config.toml").write_text(f'''check_for_update_on_startup = false
project_doc_max_bytes = 0
sandbox_mode = "read-only"
model_provider = "local_fixture"
model = "gpt-5"
[model_providers.local_fixture]
name = "Local"
base_url = "http://127.0.0.1:{model.server_port}/v1"
wire_api = "responses"
requires_openai_auth = false
[analytics]
enabled = false
[features]
plugins = false
''', encoding="utf8")
        yield model


def completed(writer, turn):
    result = writer.wait(lambda m: m.get("method") in ("turn/completed", "error"))["params"]["turn"]
    assert result["id"] == turn and result["status"] == "completed"


def reply(writer, thread, turn, n):
    event = writer.wait(lambda m: "method" in m and ("id" in m or m["method"] in ("error", "turn/completed")))
    assert event["method"] == "item/tool/call"
    params = event["params"]
    assert params["threadId"] == thread and params["turnId"] == turn and params["callId"] == f"call_{n}"
    assert params["tool"] == TOOL and not params.get("namespace") and params["arguments"] == {}
    writer.send(dict(id=event["id"], result=dict(contentItems=OUTPUT, success=True)))


def pages(read):
    rows, cursors, cursor = [], set(), None
    while True:
        response = read(cursor)
        rows.extend(response["data"])
        cursor = response.get("nextCursor")
        if not cursor:
            return rows, len(cursors) + 1
        assert cursor not in cursors and len(cursors) < 4
        cursors.add(cursor)


def details(observer, thread, turn):
    rows, _ = pages(lambda cursor: observer.request("thread/items/list", dict(
        threadId=thread, turnId=turn, sortDirection="asc", limit=2, cursor=cursor)))
    assert all(row["turnId"] == turn for row in rows)
    items = [row["item"] for row in rows]
    assert len({item["id"] for item in items}) == len(items)
    return items


def check_stage(observer, thread, ids, previous, *, done=False):
    expected = ["userMessage", "dynamicToolCall"] if not previous else [
        "userMessage", "dynamicToolCall", "dynamicToolCall"]
    if done:
        expected.append("agentMessage")
    # The writer's output and the reader's persisted view need not be simultaneous.
    deadline = time.monotonic() + 10
    while True:
        limit = 1 if previous else 4
        turns = page(observer, thread, "summary", limit)["data"]
        if turns and turns[0]["id"] == ids[-1]:
            assert [turn["id"] for turn in turns] == ids[::-1][:limit]
            items = details(observer, thread, ids[-1])
            keys = [item["id"] for item in items]
            assert keys[:len(previous)] == previous
            kinds = [item["type"] for item in items]
            assert kinds == expected[:len(items)]
            if kinds == expected and turns[0]["status"] in ({"completed"} if done else {"interrupted", "inProgress"}):
                for call in items[1:3]:
                    assert call["tool"] == TOOL and call["success"] is True and call["contentItems"] == OUTPUT
                if done:
                    assert items[-1]["text"] == "Reply 7"
                return keys
        assert time.monotonic() < deadline
        time.sleep(.1)


def check_history(observer, thread, ids, latest):
    rows, count = pages(lambda cursor: page(observer, thread, "full", 4, cursor))
    assert count > 1 and [row["id"] for row in rows] == ids[::-1]
    assert [item["id"] for item in rows[0]["items"]] == latest
    for index, turn in enumerate(reversed(rows)):
        assert turn["status"] == "completed"
        items = turn["items"]
        assert len(items) == (4 if index == 7 else 2)
        assert items[0]["type"] == "userMessage" and items[0]["content"][0]["text"] == f"Input {index}"
        assert items[-1]["type"] == "agentMessage" and items[-1]["text"] == f"Reply {index}"
    return count


def start_saved_turn(writer, home, model, **settings):
    """Leave the last turn paused after one saved tool. The caller controls the next two responses."""
    tool = dict(type="function", name=TOOL, description="Return a synthetic value",
                inputSchema=dict(type="object", properties={}, additionalProperties=False))
    thread = writer.request("thread/start", dict(cwd=str(home), dynamicTools=[tool], **settings))["thread"]["id"]
    ids = []
    for i in range(8):
        args = dict(threadId=thread, input=[dict(type="text", text=f"Input {i}")])
        ids.append(writer.request("turn/start", args)["turn"]["id"])
        if i < 7:
            completed(writer, ids[-1])
    assert len(set(ids)) == 8 and all(isinstance(key, str) and key for key in ids)
    reply(writer, thread, ids[-1], 7)
    assert model.reached.get(timeout=20) == 8
    return thread, ids


def run(home, executable):
    with fixture(home) as model, contextlib.closing(Stdio(executable, home)) as writer:
        thread, ids = start_saved_turn(writer, home, model)
        with contextlib.closing(Stdio(executable, home, observer=True)) as observer:
            observer.expect_conflict(thread)
            first = check_stage(observer, thread, ids, [])
            model.release[8].set()
            reply(writer, thread, ids[-1], 8)
            assert model.reached.get(timeout=20) == 9
            second = check_stage(observer, thread, ids, first)
            model.release[9].set()
            completed(writer, ids[-1])
            final = check_stage(observer, thread, ids, second, done=True)
            count = check_history(observer, thread, ids, final)
            assert model.requests == 10 and model.reached.empty()
            return dict(ok=True, turns=len(ids), history_pages=count, writer_conflict=True, resume_attempts=1,
                        saved_tools=[len(first) - 1, len(second) - 1, len(final) - 2], completed=True, ordered=True)


def prompt_present(writer, thread, turn, view):
    rows = page(writer, thread, view, 4)["data"]
    assert len(rows) == 1 and rows[0]["id"] == turn and rows[0]["status"] == "interrupted"
    assert rows[0]["itemsView"] == view
    return any(item["type"] == "userMessage" for item in rows[0]["items"])


def early_stop(home, executable):
    """Compare summary and full immediately and after 250 ms, without assuming a missing prompt is an error."""
    with fixture(home, pause=True), contextlib.closing(Stdio(executable, home)) as writer:
        writer.allowed = {"thread/start", "turn/start", "turn/interrupt", "thread/turns/list"}
        rows = []
        for delay in (0, 5, 50, 150):
            row = dict(delay_ms=delay, attempts=3, missing_summary=0, missing_full=0, missing_later=0)
            for _ in range(row["attempts"]):
                thread = writer.request("thread/start", dict(cwd=str(home), approvalPolicy="never",
                                        sandbox="read-only", model="gpt-5.4"))["thread"]["id"]
                turn = writer.request("turn/start", dict(threadId=thread, input=[
                    dict(type="text", text="Synthetic stopped input")]))["turn"]["id"]

                def event(method):
                    return writer.wait(lambda msg: msg.get("method") == method and
                                       msg["params"]["turn"]["id"] == turn)["params"]["turn"]

                event("turn/started")
                if delay:
                    time.sleep(delay / 1000)
                writer.request("turn/interrupt", dict(threadId=thread, turnId=turn))
                assert event("turn/completed")["status"] == "interrupted"
                row["missing_summary"] += not prompt_present(writer, thread, turn, "summary")
                row["missing_full"] += not prompt_present(writer, thread, turn, "full")
                time.sleep(.25)
                row["missing_later"] += not prompt_present(writer, thread, turn, "summary")
            rows.append(row)
        return dict(ok=True, stopped=rows)


def main():
    parser = SafeParser(description=__doc__)
    parser.add_argument("--codex", required=True, type=Path, help="Existing native Codex CLI executable")
    parser.add_argument("--temp-root", type=Path, help="Existing parent for an isolated temporary home")
    parser.add_argument("--early-stop", action="store_true", help="Measure availability of stopped input")
    options = parser.parse_args()
    try:
        if not __debug__:
            raise RuntimeError("assertions required")
        executable = options.codex.resolve(strict=True)
        assert executable.is_file() and (os.name != "nt" or executable.suffix.lower() == ".exe")
        parent = (options.temp_root or Path(tempfile.gettempdir())).resolve(strict=True)
        with tempfile.TemporaryDirectory(dir=parent, prefix="st") as directory:
            home = Path(directory).resolve()
            assert home.parent == parent
            result = (early_stop if options.early_stop else run)(home, str(executable))
    except Exception as error:
        trace, check = error.__traceback__, 0
        while trace:
            if trace.tb_frame.f_code.co_filename == __file__:
                check = trace.tb_lineno
            trace = trace.tb_next
        print(encoded(dict(ok=False, check=check, assertion=isinstance(error, AssertionError))))
        return 1
    print(encoded(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
