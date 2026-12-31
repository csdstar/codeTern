#!/usr/bin/env python3
"""Exercise saved output and two clients against one disposable local App Server.

Use --expect-output inline with Codex 0.165.0 and deferred with 0.180.0-alpha.5.1.
The loopback model produces one text reply. Command and MCP records are synthetic
events in a new, temporary rollout. No command or MCP invocation is submitted.
Only aggregate counters and booleans go to stdout, including on failure.
"""
import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import tempfile
import threading
import time

from history_benchmark import encoded, page, server, synthetic_rollout, template


OUTPUT = "命令结果🙂\tvalue\x1b[32m✓\x1b[0m\r\n" * 2600 + "tail\n"
MCP_TEXT = OUTPUT[:5000]


def fixture(root, options):
    seed, home = root / "s", root / "h"
    thread, source = template(seed, options)
    ids = synthetic_rollout(seed, source, thread, home, 8, 12)
    rollout = home / source.relative_to(seed)
    assert rollout.resolve().is_relative_to(home.resolve())
    events = [json.loads(line) for line in rollout.read_text(encoding="utf8").splitlines()]
    for event in events:
        payload = event["payload"]
        item = payload.get("item", {})
        if item.get("type") != "CommandExecution":
            continue
        failed = item["id"].endswith("-1")
        if payload["turn_id"] == ids[-1]:
            item.update(aggregated_output=OUTPUT, exit_code=3 if failed else 0,
                        status="failed" if failed else "completed")
        elif payload["turn_id"] == ids[-2]:
            call = dict(type="McpToolCall", id=item["id"], server="synthetic", tool="report", arguments={})
            if failed:
                call.update(status="failed", error=dict(message="Synthetic failure"))
            else:
                call.update(status="completed", result=dict(content=[dict(type="text", text=MCP_TEXT)]))
            payload["item"] = call
    rollout.write_text("".join(encoded(row) + "\n" for row in events), encoding="utf8")
    return home, thread, ids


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


def details(client, thread, turn, full, kind):
    rows, cursors = [], set()
    params = dict(threadId=thread, turnId=turn, sortDirection="asc", limit=2,
                  deferOutput=dict(commandExecution=True, mcpToolCall=True))
    while True:
        response = client.request("thread/items/list", params)
        rows.extend(response["data"])
        cursor = response.get("nextCursor")
        if not cursor:
            break
        assert cursor not in cursors and len(cursors) < 10
        cursors.add(cursor)
        params["cursor"] = cursor
    assert cursors and all(row["turnId"] == turn for row in rows)
    assert [row["item"]["id"] for row in rows] == [item["id"] for item in full["items"]]
    calls = [row for row in rows if row["item"]["type"] == kind]
    assert [row["item"]["status"] for row in calls] == ["completed", "failed"]
    ok, failed = calls
    deferred = ok.get("outputDeferred", False)
    assert isinstance(deferred, bool) and not failed.get("outputDeferred", False)
    if kind == "commandExecution":
        assert ok["item"]["aggregatedOutput"] == (None if deferred else OUTPUT)
        assert failed["item"]["exitCode"] == 3 and failed["item"]["aggregatedOutput"] == OUTPUT
    else:
        blocks = ok["item"]["result"]["content"]
        assert (not blocks) if deferred else (len(blocks) == 1 and blocks[0]["text"] == MCP_TEXT)
        assert failed["item"]["error"]["message"] == "Synthetic failure"
    for row in calls:
        item_id = row["item"]["id"]
        result = client.request("thread/items/read", dict(threadId=thread, turnId=turn, itemIds=[item_id]))
        entry, = result["data"]
        assert entry["turnId"] == turn and not entry.get("outputDeferred", False)
        item = entry["item"]
        assert item["id"] == item_id and item["type"] == kind
        expected = next(it for it in full["items"] if it["id"] == item_id)
        if kind == "commandExecution":
            assert item["aggregatedOutput"] == expected["aggregatedOutput"] == OUTPUT
        elif row is ok:
            assert item["result"] == expected["result"]
            assert item["result"]["content"][0]["text"] == MCP_TEXT
        else:
            assert item["error"] == expected["error"]
    return deferred, len(cursors) + 1


def run(root, options):
    home, thread, ids = fixture(root, options)
    with server(home, options) as connect, connect() as owner, connect() as peer:
        cold = page(owner, thread, "notLoaded", 4)
        attach(owner, thread)
        # Concurrent reads on separate sockets. The peer has not subscribed yet.
        ready = threading.Barrier(2, timeout=5)

        def concurrent_read(client):
            ready.wait()
            return page(client, thread, "summary", 4)

        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as workers:
            results = [workers.submit(concurrent_read, client) for client in (owner, peer)]
            a, b = (future.result() for future in results)
        # Experimental metadata extraction may finish between reads. Compare the
        # actual ordered timeline, including every persisted message and status.
        def timeline(response):
            return [(r["id"], r["status"], r["itemsView"], r["items"]) for r in response["data"]]

        assert timeline(a) == timeline(b)
        assert [turn["id"] for turn in a["data"]] == ids[::-1][:4]
        assert all(turn["itemsView"] == "summary" and len(turn["items"]) == 2 for turn in a["data"])
        before = page(peer, thread, "notLoaded", 4)
        resumed = attach(peer, thread)
        after = page(peer, thread, "notLoaded", 4)
        assert timeline(before) == timeline(after) and all(not turn["items"] for turn in after["data"])
        assert [r["id"] for r in after["data"]] == ids[::-1][:4]
        versions = [value.get("itemsRevision") for value in (before, resumed, after)]
        older, = page(peer, thread, "full", 1, after["nextCursor"])["data"]
        assert older["id"] == ids[-5]
        newest, previous = page(owner, thread, "full", 2)["data"]
        assert (newest["id"], previous["id"]) == (ids[-1], ids[-2])
        command, n = details(peer, thread, ids[-1], newest, "commandExecution")
        mcp, m = details(peer, thread, ids[-2], previous, "mcpToolCall")
        if options.expect_output:
            assert command == mcp == (options.expect_output == "deferred")
        for turn, key in ((ids[0], "cmd-7-0"), (ids[-1], "synthetic-unknown")):
            response = peer.request("thread/items/read", dict(threadId=thread, turnId=turn, itemIds=[key]))
            assert response["data"] == []
        return dict(ok=True, turns=len(ids), shared_clients=2, item_pages=n + m,
                    command_bytes=len(OUTPUT.encode()), mcp_bytes=len(MCP_TEXT.encode()),
                    command_deferred=command, mcp_deferred=mcp, failed_inline=True,
                    exact_outputs=True, missing_items_empty=True, cold_revision=bool(cold.get("itemsRevision")),
                    verified_revision=all(versions) and len(set(versions)) == 1)


class SafeParser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, '{"ok":false,"arguments":false}\n')


def main():
    parser = SafeParser(description=__doc__)
    parser.add_argument("--codex", required=True, type=Path, help="Existing native Codex CLI executable")
    parser.add_argument("--temp-root", type=Path, help="Existing folder for a new short-lived test home")
    parser.add_argument("--expect-output", choices=("inline", "deferred"))
    options = parser.parse_args()
    options.latency_ms, options.kib_per_second = 0, 100_000
    try:
        if not __debug__:
            raise RuntimeError("assertions required")
        executable = options.codex.resolve(strict=True)
        assert executable.is_file() and (os.name != "nt" or executable.suffix.lower() == ".exe")
        options.codex = str(executable)
        parent = (options.temp_root or Path(tempfile.gettempdir())).resolve(strict=True)
        with tempfile.TemporaryDirectory(dir=parent, prefix="p") as directory:
            root = Path(directory).resolve()
            assert root.parent == parent
            result = run(root, options)
    except Exception as error:
        # A traceback, server error or argument may embed a local path. Only
        # report the failing check's line number in this file.
        trace, check = error.__traceback__, 0
        while trace:
            if trace.tb_frame.f_code.co_filename == __file__:
                check = trace.tb_lineno
            trace = trace.tb_next
        print(json.dumps(dict(ok=False, check=check, assertion=isinstance(error, AssertionError))))
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
