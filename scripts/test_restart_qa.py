import subprocess
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import uuid

import restart_qa as qa


class RestartSafetyTest(unittest.TestCase):
    serial = "emulator-5584"
    adb = ["adb", "-s", serial]

    def test_rejects_real_devices_ambiguous_serials_and_other_targets_before_stopping_a_process(self):
        with patch("restart_qa.subprocess.check_output") as query:
            for serial in ("", "physical", "-d", "emulator-1234 -d", "emulator-12\n"):
                with self.assertRaises(SystemExit):
                    qa.target(serial)
            query.assert_not_called()
            query.return_value = "0"
            with self.assertRaises(SystemExit):
                qa.target(self.serial)
            query.side_effect = ["1", f"instrumentation:{qa.QA_INSTRUMENTATION} (target=dev.codetern.local)"]
            with self.assertRaises(SystemExit):
                qa.target(self.serial)

    def test_unrelated_output_or_early_crash_is_not_a_simulated_interruption(self):
        with patch("restart_qa.subprocess.Popen") as start, patch("restart_qa.subprocess.run") as run:
            def launch(*args, stdout, **kwargs):
                stdout.write(b"INSTRUMENTATION_STATUS: awaitingAck=another-run\n")
                stdout.flush()
                return Mock(poll=Mock(side_effect=[None, 1, 1]))
            start.side_effect = launch
            with self.assertRaises(RuntimeError):
                qa.interrupt_write(self.adb, uuid.uuid4())
            run.assert_not_called()

    def test_targets_only_qa_at_the_exact_in_flight_marker(self):
        fixture = uuid.uuid4()
        with patch("restart_qa.subprocess.Popen") as start, patch("restart_qa.subprocess.run") as run:
            def launch(command, stdout, **kwargs):
                self.assertEqual(command[-1], qa.QA_INSTRUMENTATION)
                stdout.write(f"INSTRUMENTATION_STATUS: awaitingAck={fixture}\n".encode())
                stdout.flush()
                return Mock(poll=Mock(side_effect=[None, 0]))
            start.side_effect = launch
            run.return_value = SimpleNamespace(returncode=1)
            qa.interrupt_write(self.adb, fixture)
            self.assertEqual([x.args[0] for x in run.call_args_list], [
                self.adb + ["shell", "am", "force-stop", "dev.codetern.qa"],
                self.adb + ["shell", "pidof", "dev.codetern.qa"],
            ])

    def test_a_skipped_missing_or_duplicated_case_cannot_pass(self):
        with patch("restart_qa.subprocess.run") as run:
            success = "INSTRUMENTATION_STATUS_CODE: 0\n"
            footer = "OK (1 test)\nINSTRUMENTATION_CODE: -1\n"
            for out in ("", footer, "INSTRUMENTATION_STATUS_CODE: -4\n" + footer,
                        success + success + footer, success + "FAILURES!!!\n"):
                run.return_value = subprocess.CompletedProcess([], 0, stdout=out)
                with self.assertRaises(RuntimeError):
                    qa.run_stage(self.adb, uuid.uuid4(), "review")


if __name__ == "__main__":
    unittest.main()
