import subprocess
import unittest
from unittest.mock import patch

from ci_android29 import hosted_avd, prepare, primary_pid, runtime_heap


CI = {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted",
      "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "2"}
NAME = "codetern-ci-29-123-2"
PROCESSES = ("shell", "ps", "-A", "-o", "PID,PPID,NAME")


class FakeAdb:
    def __init__(self):
        self.properties = {
            "ro.kernel.qemu": "1", "ro.build.version.sdk": "29", "ro.product.cpu.abi": "x86_64",
            "ro.debuggable": "1", "ro.kernel.qemu.avd_name": NAME, "sys.boot_completed": "1",
            "ro.kernel.qemu.dalvik.vm.heapsize": "512m", "dalvik.vm.heapsize": "512m",
            "init.svc.bootanim": "stopped",
        }
        self.console_name = NAME
        self.heap = "16m"
        self.replacement = "512m"
        self.restarts = 0
        self.probes = 0

    def __call__(self, *args):
        if args[:2] == ("shell", "getprop"):
            return self.properties[args[2]]
        if args == ("emu", "avd", "name"):
            return self.console_name + "\nOK"
        if args == PROCESSES:
            pid = "200" if self.restarts else "100"
            return f"{pid} 1 zygote64\n250 {pid} system_server"
        if args[0] == "logcat":
            pid = "200" if self.restarts else "100"
            if "--pid=" + pid not in args:
                raise AssertionError("Wrong zygote")
            return f"option[6]=-Xmx{self.heap}\noption[7]=-Xcompiler-option\noption[8]=-Xmx16m"
        if args == ("shell", "su", "0", "setprop", "ctl.restart", "zygote"):
            self.restarts += 1
            self.heap = self.replacement
            return ""
        if args == ("shell", "pm", "path", "android"):
            self.probes += 1
            if self.probes == 1:
                raise subprocess.CalledProcessError(1, args)
            return "package:/system/framework/framework-res.apk"
        if args == ("shell", "dumpsys", "window", "displays"):
            return "  mCurrentFocus=Window{1 u0 Launcher}"
        raise AssertionError(args)


@patch("ci_android29.time.sleep", return_value=None)
class RuntimeHealthTest(unittest.TestCase):
    def setUp(self):
        # Keep simulated startup messages separate from the actual AVD diagnostics.
        output = patch("ci_android29.print")
        output.start()
        self.addCleanup(output.stop)

    def test_only_the_hosted_run_can_select_an_avd(self, _):
        self.assertEqual(hosted_avd(CI), NAME)
        for key in CI:
            with self.subTest(key=key), self.assertRaises(SystemExit):
                hosted_avd({**CI, key: "other"})

    def test_selects_only_the_init_owned_parent_of_system_server(self, _):
        table = " PID PPID NAME\n 11 1 zygote64\n 13 11 zygote64\n 7 1 zygote\n"
        self.assertEqual("11", primary_pid(table + " 88 11 system_server"))
        self.assertIsNone(primary_pid(table))
        self.assertIsNone(primary_pid(table + " 88 13 system_server"))
        self.assertIsNone(primary_pid(table + "55 1 zygote64\n88 11 system_server\n89 55 system_server"))

    def test_missing_or_compiler_only_log_cannot_authorize_restart(self, _):
        self.assertIsNone(runtime_heap(""))
        self.assertIsNone(runtime_heap("option[18]=-Ximage-compiler-option\noption[19]=-Xmx16m"))
        for value in ("512m", "64m", "unknown"):
            adb = FakeAdb()
            adb.heap = value
            prepare(adb, NAME)
            self.assertEqual(0, adb.restarts)

    def test_wrong_identity_or_boot_settings_never_trigger_commands(self, _):
        for key in (*FakeAdb().properties, "console"):
            if key == "init.svc.bootanim":
                continue
            adb = FakeAdb()
            if key == "console":
                adb.console_name = NAME + "-other"
            else:
                adb.properties[key] = "wrong"
            with self.subTest(key=key), self.assertRaises(SystemExit):
                prepare(adb, NAME)
            self.assertEqual(0, adb.restarts)

    def test_runtime_or_avd_swap_between_checks_aborts(self, _):
        for probe in [PROCESSES, ("emu", "avd", "name")]:
            adb = FakeAdb()
            calls = []

            def swapped(*args):
                calls.append(args)
                if args == probe and calls.count(args) > 1:
                    return "111"
                return adb(*args)

            with self.subTest(probe=probe), self.assertRaises(SystemExit):
                prepare(swapped, NAME)
            self.assertEqual(0, adb.restarts)

    def test_default_16m_without_a_larger_boot_target_is_left_alone(self, _):
        adb = FakeAdb()
        adb.properties["ro.kernel.qemu.dalvik.vm.heapsize"] = "16m"
        adb.properties["dalvik.vm.heapsize"] = "16m"
        with self.assertRaises(SystemExit):
            prepare(adb, NAME)
        self.assertEqual(0, adb.restarts)

    def test_waits_for_services_and_rechecks_the_replacement_only_once(self, _):
        adb = FakeAdb()
        prepare(adb, NAME)
        self.assertEqual(2, adb.probes)
        prepare(adb, NAME)
        self.assertEqual(1, adb.restarts)

    def test_bad_replacement_is_a_failure_not_a_retry_loop(self, _):
        adb = FakeAdb()
        adb.replacement = "16m"
        with self.assertRaises(SystemExit):
            prepare(adb, NAME)
        self.assertEqual(1, adb.restarts)

    def test_timeout_does_not_retry_the_restart(self, _):
        adb = FakeAdb()
        adb.properties["init.svc.bootanim"] = "running"
        with patch("ci_android29.time.monotonic", side_effect=[0, 0, 121]), self.assertRaises(SystemExit):
            prepare(adb, NAME)
        self.assertEqual(1, adb.restarts)


if __name__ == "__main__":
    unittest.main()
