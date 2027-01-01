"""The log reader must reject ambiguous samples and never copy unrelated log text."""
import contextlib
import io
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

import history_device_metrics as metrics


def complete():
    rows = ["other log data ignored"]
    for kind in metrics.KINDS:
        for key in sorted(metrics.EXPECTED[kind]):
            fields = metrics.FIELDS[kind].split()
            if kind == "cache":
                fields += metrics.CACHE_FIELDS[key[-1]].split()
            row = dict.fromkeys(fields, "1")
            if "truncated" in row:
                row["truncated"] = "false"
            if kind == "wire":
                n, view = key
                turns = 3 if n == "3" else (20 if view == "full" else 4)
                size = 20 * 2 * 32768 if turns == 20 else 0
                row.update(total=n, view=view, turns=str(turns), output_bytes=str(size), visible_ms="2.5",
                           rx_bytes=str(size + 10), rtt_ms="150", simulated_kib_s="256")
            elif kind == "offline":
                row.update(stage=key[0], rpc_messages="0")
            else:
                row.update(input_mib=key[0], stage=key[1])
                if key[1] == "unchanged":
                    row["changed_items"] = "0"
            rows.append("I System.out: RESULT " + kind + " " + " ".join(f"{k}={v}" for k, v in row.items()))
    return rows


class MetricsTest(unittest.TestCase):
    def test_process_counter_reset_does_not_pollute_other_runs_or_erase_timings(self):
        lines = complete()
        first = metrics.parse_run(lines)
        lines[-1] = lines[-1].replace("allocated_bytes=1", "allocated_bytes=-234")
        second = metrics.parse_run(lines)
        self.assertEqual("1", first["wire"]["3", "summary"]["allocated_bytes"])
        self.assertEqual("null", second["wire"]["3", "summary"]["allocated_bytes"])
        self.assertEqual("-234", list(second["cache"].values())[-1]["allocated_raw_delta"])
        summary = metrics.summary([first, second])
        self.assertEqual(1, summary["invalid_allocation_runs"])
        self.assertEqual(2.5, summary["visible_ms"]["1000_summary"]["median"])

    def test_missing_duplicated_malformed_or_non_offline_read_is_rejected(self):
        rows = complete()
        for invalid in [rows[:-1], rows + rows[1:2], rows[:-1] + [rows[-1] + " stage=patch"]]:
            with self.assertRaises(ValueError):
                metrics.parse_run(invalid)
        for old, new in [("rpc_messages=0", "rpc_messages=1"), ("visible_ms=2.5", "visible_ms=NaN"),
                         ("stage=initial", "stage=initial extra=private"), ("heap_after=1", "heap_after==1"),
                         ("view=full", "view=+private"), ("turns=20", "turns=21")]:
            modified = [r.replace(old, new) for r in rows]
            self.assertNotEqual(rows, modified)
            with self.assertRaises(ValueError):
                metrics.parse_run(modified)

    def test_export_has_fixed_schema_and_does_not_echo_paths_or_other_log_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "private.log"
            log.write_text("\n".join(complete()), encoding="utf8")
            for files, code in [([str(log)], 0), ([str(log), str(log)], 1)]:
                with patch("sys.argv", ["metrics", "--api", "35", "--csv", "wire", *files]), \
                        contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()) as err:
                    self.assertEqual(code, metrics.main())
                if not code:
                    self.assertEqual(5, len(out.getvalue().splitlines()))
                else:
                    self.assertEqual("", out.getvalue())
                for text in ("private", "other log data", tmp):
                    self.assertNotIn(text, out.getvalue() + err.getvalue())


if __name__ == "__main__":
    unittest.main()
