"""Exercise benchmark guards without launching any process or opening a network socket."""
import hashlib
import io
import os
from pathlib import Path
import subprocess
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from history_benchmark import (
    CUT_BYTES, CUT_MESSAGE, LoopbackClient, MeasuredClient, attach, check_history, encoded,
    interrupt_page, listener_port, server,
)


def response(rpc_id, turn_id, size):
    payload = encoded(dict(id=rpc_id, result=dict(data=[dict(id=turn_id, text="x" * size)])))
    return payload.encode()


def fake_reader(payload):
    client = MeasuredClient.__new__(MeasuredClient)
    client.rx = client.rate = 0
    client.next_id = 12
    client.proc = SimpleNamespace(stdout=io.BytesIO(payload), terminate=Mock(), wait=Mock(), poll=Mock(return_value=0))
    client.target = client.interrupted = None
    client.interrupt_next_page("expected")
    return client


def row(index):
    return dict(id=f"turn-{index}", status="completed", itemsView="full", items=[
        dict(id="prompt", type="userMessage", content=[dict(text=f"Synthetic turn {index}")]),
        dict(id=f"cmd-{index}-0", type="commandExecution", aggregatedOutput="z"),
        dict(id=f"cmd-{index}-1", type="commandExecution", aggregatedOutput="z"),
        dict(id="reply", type="agentMessage", text=f"Sample reply {index}"),
    ])


class HistoryBenchmarkTest(unittest.TestCase):
    def test_loopback_only_accepts_the_local_cli_startup_line(self):
        self.assertEqual(65535, listener_port(b"  listening on: ws://127.0.0.1:65535\r\n"))
        for endpoint in ("127.0.0.1:0", "127.0.0.1:65536", "127.0.0.1:1/path", "localhost:1234",
                         "127.0.0.1:7@remote.invalid", "192.0.2.1:1", "0.0.0.0:80"):
            self.assertIsNone(listener_port(f"listening on: ws://{endpoint}".encode()))
        self.assertIsNone(listener_port(b"debug: listening on: ws://127.0.0.1:7"))

    def test_only_the_private_listener_receives_a_token_digest(self):
        options = SimpleNamespace(codex="fixture", loopback=True)
        home, token = Path("isolated"), "a" * 64
        with patch.dict(os.environ, CODEX_API_KEY="private", OPENAI_API_KEY="private"), \
                patch("history_benchmark.secrets.token_hex", return_value=token) as random_token, \
                patch("history_benchmark.subprocess.Popen") as start, \
                patch("history_benchmark.LoopbackClient") as client:
            proc = start.return_value
            proc.stdout = io.BytesIO(b"startup\n  listening on: ws://127.0.0.1:43432\n")
            proc.poll.return_value = None
            with server(home, options) as connect:
                with connect():
                    pass
                client.assert_called_once_with((43432, token), home, options)
                client.return_value.close.assert_called_once()
                proc.terminate.assert_not_called()
            random_token.assert_called_once_with(32)
            self.assertEqual(["fixture", "app-server", "--listen", "ws://127.0.0.1:0",
                              "--ws-auth", "capability-token", "--ws-token-sha256",
                              hashlib.sha256(token.encode()).hexdigest()], start.call_args.args[0])
            env = start.call_args.kwargs["env"]
            self.assertEqual(str(home), env["CODEX_HOME"])
            self.assertEqual(str(home), env["HOME"])
            self.assertNotIn("OPENAI_API_KEY", env)
            self.assertNotIn("CODEX_API_KEY", env)
            self.assertNotIn(token, env.values())
            proc.terminate.assert_called_once()
            proc.wait.assert_called_once()
            self.assertTrue(proc.stdout.closed)

    def test_refused_startup_cleans_up_without_falling_back_or_reporting_logs(self):
        with patch("history_benchmark.subprocess.Popen") as start, patch("history_benchmark.private_socket") as unix:
            proc = start.return_value
            proc.stdout = io.BytesIO(b"private details\nlistening on: ws://0.0.0.0:8080\n")
            proc.poll.return_value = None
            proc.wait.side_effect = [subprocess.TimeoutExpired("fixture", 15), 0]
            with self.assertRaises(RuntimeError) as failure:
                with server(Path("isolated"), SimpleNamespace(codex="fixture", loopback=True)):
                    self.fail("invalid listener")
            self.assertNotIn("private", str(failure.exception))
            proc.terminate.assert_called_once()
            proc.kill.assert_called_once()
            self.assertTrue(proc.stdout.closed)
            unix.assert_not_called()

    def test_invalid_upgrade_closes_the_client_and_keeps_headers_private(self):
        for reply in (b"", b"HTTP/1.1 403 Forbidden\r\n\r\n",
                      b"HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: wrong\r\n\r\n"):
            with patch("history_benchmark.socket.create_connection") as opened:
                sock = opened.return_value
                outgoing, incoming = io.BytesIO(), io.BytesIO(reply)
                sock.makefile.side_effect = (outgoing, incoming)
                with self.assertRaises(RuntimeError) as failure:
                    LoopbackClient((1234, "test-only"), Path("isolated"), SimpleNamespace())
                self.assertNotIn("test-only", str(failure.exception))
                opened.assert_called_once_with(("127.0.0.1", 1234), timeout=5)
                sock.close.assert_called_once()
                self.assertTrue(incoming.closed and outgoing.closed)

    def test_local_cut_closes_only_the_matching_socket(self):
        client = LoopbackClient.__new__(LoopbackClient)
        client.sock = Mock()
        client.sock.fileno.side_effect = [10, -1, -1]
        client.proc = SimpleNamespace(stdin=io.BytesIO(), stdout=io.BytesIO(response(13, "expected", 2000)))
        client.rx = client.rate = 0
        client.next_id = 12
        client.target = client.interrupted = None
        client.interrupt_next_page("expected")
        with self.assertRaisesRegex(ConnectionError, CUT_MESSAGE):
            client.read_payload(len(response(13, "expected", 2000)))
        self.assertEqual(CUT_BYTES, client.interrupted["cut_bytes"])
        self.assertTrue(client.interrupted["socket_closed"])
        self.assertNotIn("proxy_closed", client.interrupted)
        client.close()
        client.sock.close.assert_called_once()

    def test_unix_remains_the_default_transport(self):
        with patch("history_benchmark.subprocess.Popen") as start, \
                patch("history_benchmark.private_socket") as unix, \
                patch("history_benchmark.MeasuredClient") as client:
            unix.return_value.exists.return_value = True
            start.return_value.poll.return_value = None
            options = SimpleNamespace(codex="fixture")
            home = Path("isolated")
            with server(home, options) as connect, connect():
                self.assertEqual("unix://" + str(unix.return_value), start.call_args.args[0][-1])
                client.assert_called_once_with(["fixture", "app-server", "proxy", "--sock", str(unix.return_value)],
                                               home, options)

    def test_cut_is_partial_and_targets_only_the_armed_reply(self):
        unrelated = [b'{"method":"thread/status/changed"}', response(12, "expected", 1300),
                     response(13, "different", 1300)]
        for size in (1100, 90_000):
            target = response(13, "expected", size)
            client = fake_reader(b"".join(unrelated) + target)
            for frame in unrelated:
                self.assertEqual(frame, client.read_payload(len(frame)))
            client.proc.terminate.assert_not_called()
            with self.assertRaisesRegex(ConnectionError, CUT_MESSAGE):
                client.read_payload(len(target))
            client.proc.terminate.assert_called_once_with()
            client.proc.wait.assert_called_once()
            self.assertEqual(sum(map(len, unrelated)) + CUT_BYTES, client.proc.stdout.tell())
            self.assertEqual(CUT_BYTES, client.interrupted["cut_bytes"])
            self.assertGreater(client.interrupted["frame_bytes"], CUT_BYTES)

    def test_a_normal_response_or_unrelated_error_is_not_a_simulated_failure(self):
        client = Mock(interrupted=None)
        with patch("history_benchmark.page", return_value={"data": []}):
            with self.assertRaises(AssertionError):
                interrupt_page(client, "t", "summary", 4, "expected")
        with patch("history_benchmark.page", side_effect=RuntimeError("unexpected error")):
            with self.assertRaisesRegex(RuntimeError, "unexpected error"):
                interrupt_page(client, "t", "summary", 4, "expected")

    def test_id_order_missing_rows_duplicate_cursors_and_corrupt_tools_are_checked(self):
        ids = [f"turn-{i}" for i in range(3)]
        first = dict(data=[row(2)], nextCursor="older")
        second = dict(data=[row(1), row(0)])
        rows, count = check_history(None, "t", ids, "full", [first, second], 1)
        self.assertEqual(ids[::-1], [message[0] for message in rows])
        self.assertEqual(count, 2)
        broken = row(1)
        broken["items"][1]["aggregatedOutput"] = ""
        for bad in (dict(data=[row(1)]), dict(data=[row(2), row(1)]), dict(data=[row(0), row(1)]),
                    dict(data=[broken, row(0)]), dict(data=[row(1)], nextCursor="older")):
            with self.assertRaises(AssertionError):
                check_history(None, "t", ids, "full", [first, bad], 1)

    def test_only_the_readiness_response_can_retry_resume(self):
        readiness = RuntimeError("thread/resume: {'code': -32601, 'message': 'list_turns is not supported yet'}")
        client = Mock()
        client.request.side_effect = (readiness, dict(thread=dict(id="t", turns=[])))
        with patch("history_benchmark.time.sleep") as wait:
            attach(client, "t")
            wait.assert_called_once_with(.3)
        self.assertEqual(2, client.request.call_count)
        client.request.reset_mock()
        client.request.side_effect = RuntimeError("thread t already has an active writer")
        with self.assertRaises(RuntimeError):
            attach(client, "t")
        client.request.assert_called_once()


if __name__ == "__main__":
    unittest.main()
