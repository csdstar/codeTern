"""Exercise the installed disposable QA app across real process death. No reinstall or data clear."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import time
import uuid

from qa_apks import QA_PACKAGE, QA_INSTRUMENTATION, emulator_adb


def target(serial):
    adb = emulator_adb(serial)
    if subprocess.check_output(adb + ["shell", "getprop", "ro.kernel.qemu"], text=True, timeout=10).strip() != "1":
        raise SystemExit("Only a disposable emulator is supported")
    installed = subprocess.check_output(adb + ["shell", "pm", "list", "instrumentation"], text=True, timeout=10)
    if f"instrumentation:{QA_INSTRUMENTATION} (target={QA_PACKAGE})" not in installed.splitlines():
        raise SystemExit("Install the matching QA debug and QA test APKs first")
    return adb


def instrument(adb, fixture, stage):
    return adb + ["shell", "am", "instrument", "-w", "-r", "-e", "class",
                  "dev.remotegpt.app.RecoveryProcessDeviceTest", "-e", "fixtureId", str(fixture),
                  "-e", "recoveryStage", stage, QA_INSTRUMENTATION]


def interrupt_write(adb, fixture):
    # Never treat a launch crash as a simulated interruption. The marker is emitted
    # after the RPC was written, while the test server deliberately withholds its ACK.
    marker = f"INSTRUMENTATION_STATUS: awaitingAck={fixture}"
    with tempfile.TemporaryDirectory() as directory:
        log = Path(directory) / "arm.log"
        with log.open("wb") as output:
            proc = subprocess.Popen(instrument(adb, fixture, "arm"), stdout=output, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 60
                while time.monotonic() < deadline and proc.poll() is None:
                    if marker in log.read_text(encoding="utf-8", errors="replace").splitlines():
                        subprocess.run(adb + ["shell", "am", "force-stop", QA_PACKAGE], check=True, timeout=15)
                        proc.wait(timeout=15)
                        if subprocess.run(adb + ["shell", "pidof", QA_PACKAGE], stdout=subprocess.PIPE,
                                          timeout=10).returncode != 1:
                            raise RuntimeError("QA process did not stop")
                        return
                    time.sleep(0.2)
                raise RuntimeError("The QA app did not reach the pending permission write")
            finally:
                if proc.poll() is None:
                    proc.terminate()  # Just this adb client.
                    proc.wait(timeout=10)


def run_stage(adb, fixture, stage):
    result = subprocess.run(instrument(adb, fixture, stage), check=True,
                            stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace", timeout=90)
    lines = result.stdout.splitlines()
    if ("OK (1 test)" not in lines or lines.count("INSTRUMENTATION_STATUS_CODE: 0") != 1
            or "INSTRUMENTATION_CODE: -1" not in lines):
        raise RuntimeError(f"QA {stage} did not complete exactly one test")
    print(f"QA {stage} passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", ""))
    parser.add_argument("--verify-upgrade", type=uuid.UUID, help="Fixture ID seeded using the 0.2.0 test APK")
    args = parser.parse_args()
    adb = target(args.serial)
    if args.verify_upgrade:
        run_stage(adb, args.verify_upgrade, "upgrade")
        return
    fixture = uuid.uuid4()
    interrupt_write(adb, fixture)
    print("QA stopped after sending the synthetic settings update, before the ACK")
    run_stage(adb, fixture, "review")
    run_stage(adb, fixture, "verify")


if __name__ == "__main__":
    main()
