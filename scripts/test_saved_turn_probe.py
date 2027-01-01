"""Exercise the saved-turn probe's invariants without sockets or native processes."""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import saved_turn_probe as probe


class SavedTurnProbeTest(unittest.TestCase):
    def test_observer_uses_a_private_home_and_can_attempt_resume_only_once(self):
        proc = Mock(stdin=io.BytesIO(), stdout=io.BytesIO(
            b'{"id":1,"result":{}}\n{"id":2,"error":{"code":-32600,"message":"thread t already has an active writer"}}\n'))
        home = Path("new_home")
        with patch.dict(os.environ, OPENAI_API_KEY="not-inherited", CODEX_API_KEY="not-inherited"), \
                patch("saved_turn_probe.subprocess.Popen", return_value=proc) as start, \
                contextlib.closing(probe.Stdio("fixture", home, observer=True)) as reader:
            reader.expect_conflict("t")
            for method in ["thread/resume", "turn/start", "thread/start", "command/exec", "initialized", None]:
                with self.assertRaises(RuntimeError):
                    reader.send(dict(method=method))
            self.assertEqual({"thread/turns/list", "thread/items/list"}, reader.allowed)
            self.assertEqual(["initialize", "initialized", "thread/resume"],
                             [json.loads(row)["method"] for row in proc.stdin.getvalue().splitlines()])
            self.assertEqual(home, start.call_args.kwargs["cwd"])
            env = start.call_args.kwargs["env"]
            self.assertEqual({str(home)}, {env[k] for k in ("HOME", "USERPROFILE", "CODEX_HOME")})
            self.assertNotIn("not-inherited", env.values())

    def test_no_write_on_unexpected_request_or_unrelated_rpc_failure(self):
        reader = Mock(next_id=1)
        for result in [{"result": {}}, {"error": {"code": -32600, "message": "other"}}]:
            reader.wait.return_value = result
            with self.assertRaises(AssertionError):
                probe.Stdio.expect_conflict(reader, "t")
        writer = Mock()
        params = dict(threadId="t", turnId="a", callId="call_7", tool=probe.TOOL, arguments={})
        for override in [dict(tool="other"), dict(namespace="other"), dict(turnId="wrong"), dict(arguments={"x": 1})]:
            writer.wait.return_value = dict(method="item/tool/call", id=4, params=params | override)
            with self.assertRaises(AssertionError):
                probe.reply(writer, "t", "a", 7)
        writer.send.assert_not_called()

    def test_changed_prefix_duplicate_items_and_cyclic_cursors_fail(self):
        reader = Mock()
        first = dict(type="userMessage", id="u")
        call = dict(type="dynamicToolCall", id="c", tool=probe.TOOL, success=True, contentItems=probe.OUTPUT)
        turns = dict(data=[dict(id="a", status="interrupted")])

        def rows(*items):
            return dict(data=[dict(turnId="a", item=item) for item in items])

        for items in [(first, call, call), (first, call | {"id": "different"}, call)]:
            reader.request.side_effect = [turns, rows(*items)]
            with self.assertRaises(AssertionError):
                probe.check_stage(reader, "t", ["a"], ["u", "c"])
        reader.request.side_effect = [turns, rows(first, call), turns, rows(first, call, call | {"id": "d"})]
        with patch("saved_turn_probe.time.sleep"):
            self.assertEqual(["u", "c", "d"], probe.check_stage(reader, "t", ["a"], ["u", "c"]))
        with self.assertRaises(AssertionError):
            probe.pages(lambda _: dict(data=[], nextCursor="again"))

    def test_order_and_message_checks_include_older_pages(self):
        ids = list("abcdefgh")
        rows = [dict(id=key, status="completed", items=[
            dict(type="userMessage", id="u", content=[dict(text=f"Input {i}")]),
            *([dict(id="c"), dict(id="d")] if i == 7 else []),
            dict(type="agentMessage", id="r", text=f"Reply {i}"),
        ]) for i, key in enumerate(ids)][::-1]
        reader = Mock()

        def verify(data):
            reader.request.side_effect = [dict(data=data[:4], nextCursor="older"), dict(data=data[4:])]
            return probe.check_history(reader, "t", ids, ["u", "c", "d", "r"])

        self.assertEqual(2, verify(rows))
        for bad in (rows[:-1], rows + rows[-1:], rows[:4] + rows[:4], rows[:-2] + rows[-2:][::-1]):
            with self.assertRaises(AssertionError):
                verify(bad)
        rows[-1]["items"][0]["content"][0]["text"] = "wrong"
        with self.assertRaises(AssertionError):
            verify(rows)

    def test_stopped_prompt_must_belong_to_the_expected_interrupted_turn(self):
        turn = dict(id="last", status="interrupted", itemsView="summary", items=[])
        with patch("saved_turn_probe.page", return_value=dict(data=[turn])) as request:
            self.assertFalse(probe.prompt_present(None, "session", "last", "summary"))
            request.assert_called_once_with(None, "session", "summary", 4)
            turn["items"].append(dict(type="userMessage"))
            self.assertTrue(probe.prompt_present(None, "session", "last", "summary"))
            for different in (dict(id="other"), dict(status="completed"), dict(itemsView="full")):
                request.return_value = dict(data=[{**turn, **different}])
                with self.assertRaises(AssertionError):
                    probe.prompt_present(None, "session", "last", "summary")

    def test_existing_home_is_rejected_before_any_start(self):
        with tempfile.TemporaryDirectory() as root, patch("saved_turn_probe.Stdio") as start, \
                patch("saved_turn_probe.http.server.ThreadingHTTPServer") as server:
            config = Path(root) / "config.toml"
            config.write_text("keep", encoding="utf8")
            with self.assertRaises(AssertionError):
                probe.run(Path(root), "fixture")
            start.assert_not_called()
            server.assert_not_called()
            self.assertEqual("keep", config.read_text(encoding="utf8"))

    def test_failure_is_redacted_and_removes_only_the_disposable_home(self):
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as root, \
                patch.object(sys, "argv", ["probe", "--codex", sys.executable, "--temp-root", root]), \
                patch("saved_turn_probe.run", side_effect=RuntimeError("private " + root)), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            self.assertEqual(1, probe.main())
            self.assertEqual([], list(Path(root).iterdir()))
        result = json.loads(output.getvalue())
        self.assertEqual({"ok", "check", "assertion"}, set(result))
        self.assertFalse(result["ok"])
        self.assertNotIn("private", output.getvalue())
        self.assertNotIn(root, output.getvalue())


if __name__ == "__main__":
    unittest.main()
