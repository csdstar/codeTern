"""Only install and clear CodeTern's disposable QA app, never a user installation."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

APK_ROOT = Path(__file__).resolve().parents[1] / "app/build/outputs/apk"
QA_PACKAGE = "dev.codetern.qa"
QA_TEST_PACKAGE = QA_PACKAGE + ".test"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
QA_INSTRUMENTATION = QA_TEST_PACKAGE + "/" + RUNNER
ANDROID = "{http://schemas.android.com/apk/res/android}"


def emulator_adb(serial):
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise SystemExit("Use a disposable emulator. Device tests can clear the QA app data.")
    return [os.environ.get("ADB", "adb"), "-s", serial]


def _metadata(build_type, test):
    folder = (APK_ROOT / "androidTest" if test else APK_ROOT) / build_type
    apk = folder / ("app-" + build_type + ("-androidTest" if test else "") + ".apk")
    metadata = folder / "output-metadata.json"
    for path in (apk, metadata):
        if not path.is_file() or path.resolve() != path:
            raise ValueError(f"Missing or redirected QA output: {path}")
    output = json.loads(metadata.read_text(encoding="utf-8"))
    elements = output["elements"]
    if (output["artifactType"]["type"] != "APK" or
            output["applicationId"] != (QA_TEST_PACKAGE if test else QA_PACKAGE) or
            output["variantName"] != build_type + ("AndroidTest" if test else "") or
            not isinstance(elements, list) or len(elements) != 1 or
            elements[0]["type"] != "SINGLE" or elements[0]["outputFile"] != apk.name):
        raise ValueError(f"Unexpected QA output metadata: {metadata}")
    return apk


def _manifest(apk):
    tool = shutil.which("apkanalyzer")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not tool and sdk:
        tool = str(Path(sdk) / "cmdline-tools/latest/bin" / ("apkanalyzer.bat" if os.name == "nt" else "apkanalyzer"))
    if not tool:
        raise ValueError("Android SDK apkanalyzer is required to verify QA APKs")
    xml = subprocess.check_output([tool, "manifest", "print", str(apk)], timeout=60)
    return ET.fromstring(xml)


def check_qa_apks(build_type):
    """Check both packaged manifests as well as AGP metadata before the first ADB call."""
    if build_type not in ("debug", "release"):
        raise SystemExit("Expected debug or release QA outputs")
    try:
        app = _metadata(build_type, False)
        test = _metadata(build_type, True)
        main = _manifest(app)
        tests = _manifest(test)
        if main.tag != "manifest" or main.get("package") != QA_PACKAGE or main.findall("instrumentation"):
            raise ValueError(f"Unexpected application manifest: {app}")
        runners = tests.findall("instrumentation")
        if (tests.tag != "manifest" or tests.get("package") != QA_TEST_PACKAGE or len(runners) != 1 or
                runners[0].get(ANDROID + "name") != RUNNER or runners[0].get(ANDROID + "targetPackage") != QA_PACKAGE):
            raise ValueError(f"Unexpected test package, runner or target: {test}")
        return app, test
    except (OSError, ValueError, TypeError, KeyError, ET.ParseError, subprocess.SubprocessError) as error:
        raise SystemExit(f"Refusing device test. Rebuild with -PappVariant=qa. {error}") from error


def install_qa_debug(adb):
    for apk in check_qa_apks("debug"):
        subprocess.run(adb + ["install", "-r", str(apk)], check=True)
    subprocess.run(adb + ["shell", "pm", "clear", QA_PACKAGE], check=True)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python3 scripts/qa_apks.py debug|release")
    check_qa_apks(sys.argv[1])
