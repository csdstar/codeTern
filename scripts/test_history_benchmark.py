"""Exercise benchmark guards without launching any process or opening a network socket."""
import io
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from history_benchmark import CUT_BYTES, CUT_MESSAGE, MeasuredClient, attach, check_history, encoded, interrupt_page


def response(rpc_id, turn_id, size):
    payload = encoded(dict(id=rpc_id, result=dict(data=[dict(id=turn_id, text="x" * size)])))
    return payload.encode()


def fake_reader(payload):
    client = MeasuredClient.__new__(MeasuredClient)
    client.rx = client.rate = 0
    client.next_id = 12
    client.proc = SimpleNamespace(stdout=io.BytesIO(payload), terminate=Mock(), wait=Mock())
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
