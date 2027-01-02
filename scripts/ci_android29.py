"""Check the disposable API 29 runner before Gradle installs or runs any tests."""

import os
import re
import subprocess
import time

from qa_apks import emulator_adb


def hosted_avd(env):
    run, attempt = env.get("GITHUB_RUN_ID", ""), env.get("GITHUB_RUN_ATTEMPT", "")
    if (env.get("GITHUB_ACTIONS") != "true" or env.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or not re.fullmatch(r"[0-9]+", run) or not re.fullmatch(r"[0-9]+", attempt)):
        raise SystemExit("This preflight is only for a disposable GitHub-hosted AVD.")
    return f"codetern-ci-29-{run}-{attempt}"


def primary_pid(table):
    # A freshly forked app can still be called zygote64. Follow system_server
    # back to its init-owned parent instead of relying on a transient pidof.
    rows = [line.split() for line in table.splitlines()]
    roots = {row[0] for row in rows if len(row) == 3 and row[1:] == ["1", "zygote64"]}
    parents = {row[1] for row in rows if len(row) == 3 and row[2] == "system_server"}
    candidates = roots & parents
    if len(candidates) == 1 and (pid := candidates.pop()).isdecimal():
        return pid
    return None


def runtime_heap(log):
    # The image compiler has its own -Xmx options later in the same PID's log.
    for option in re.findall(r"^option\[\d+\]=(\S+)", log, re.MULTILINE):
        if option in ("-Ximage-compiler-option", "-Xcompiler-option"):
            break
        if re.fullmatch(r"-Xmx\d+[mM]", option):
            return option[4:].lower()
    return None


def prepare(adb, expected_name):
    def prop(name):
        return adb("shell", "getprop", name)

    def check_identity():
        if (prop("ro.kernel.qemu") != "1" or prop("ro.build.version.sdk") != "29"
                or prop("ro.product.cpu.abi") != "x86_64" or prop("ro.debuggable") != "1"
                or prop("ro.kernel.qemu.avd_name") != expected_name
                or adb("emu", "avd", "name").splitlines()[:1] != [expected_name]):
            raise SystemExit("Unexpected emulator. Refusing to manage its runtime.")

    def pid():
        return primary_pid(adb("shell", "ps", "-A", "-o", "PID,PPID,NAME"))

    def heap(pid):
        return runtime_heap(adb("logcat", "-d", "-b", "main", "--pid=" + pid, "-v", "raw", "-s", "zygote64:I"))

    check_identity()
    old = pid()
    if not old:
        raise SystemExit("Could not identify the Android runtime.")
    actual = heap(old)
    configured = prop("dalvik.vm.heapsize")
    print(f"API 29 zygote64 heap {actual or 'not logged'}, configured {configured}", flush=True)
    if actual != "16m":
        return

    # Android 10 may fork zygote before init.ranchu.rc supplies the heap size.
    # https://github.com/ReactiveCircus/android-emulator-runner/issues/264
    if (prop("sys.boot_completed") != "1" or configured != prop("ro.kernel.qemu.dalvik.vm.heapsize")
            or not re.fullmatch(r"\d+m", configured) or int(configured[:-1]) < 32):
        raise SystemExit("No valid boot-time heap setting. Refusing to restart.")
    check_identity()
    if pid() != old:
        raise SystemExit("Runtime changed during the check.")

    # ctl.restart is an init command, not a persistent property or a heap override.
    print("Restarting the disposable Android runtime once, before the test suite.", flush=True)
    adb("shell", "su", "0", "setprop", "ctl.restart", "zygote")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        time.sleep(2)
        try:
            new = pid()
            if (not new or new == old or prop("init.svc.bootanim") != "stopped"
                    or prop("sys.boot_completed") != "1"
                    or not adb("shell", "pm", "path", "android").startswith("package:")):
                continue
            observed = heap(new)
            if not observed:
                continue
            if observed != configured:
                raise SystemExit(f"Replacement zygote64 heap {observed}, expected {configured}.")
            if not re.search(r"mCurrentFocus=Window\{", adb("shell", "dumpsys", "window", "displays")):
                continue
            print(f"API 29 replacement runtime verified at {observed}.")
            return
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            # Activity, package and window services are unavailable during startup.
            continue
    raise SystemExit("Android runtime did not become ready after one restart.")


if __name__ == "__main__":
    avd = hosted_avd(os.environ)
    base = emulator_adb(os.environ.get("ANDROID_SERIAL", ""))

    def run(*args):
        return subprocess.check_output([*base, *args], timeout=15, text=True, errors="replace").strip()

    prepare(run, avd)
