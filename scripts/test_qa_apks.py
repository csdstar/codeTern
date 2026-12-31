import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import qa_apks as qa


class QaApkTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.manifests = {}
        self.adb = ["adb", "-s", "emulator-5554"]
        patches = [
            patch.object(qa, "APK_ROOT", self.root),
            patch("qa_apks.shutil.which", return_value="apkanalyzer"),
            patch("qa_apks.subprocess.check_output", side_effect=self.manifest),
            patch("qa_apks.subprocess.run"),
        ]
        for change in patches:
            change.start()
            self.addCleanup(change.stop)
        self.run_command = qa.subprocess.run
        self.app, self.test = self.outputs("debug")

    def outputs(self, variant):
        paths = []
        for test in (False, True):
            package = "dev.codetern.qa" + (".test" if test else "")
            folder = (self.root / "androidTest" if test else self.root) / variant
            folder.mkdir(parents=True)
            apk = folder / ("app-" + variant + ("-androidTest" if test else "") + ".apk")
            apk.write_bytes(b"mock apk")
            (folder / "output-metadata.json").write_text(json.dumps({
                "artifactType": {"type": "APK"},
                "applicationId": package,
                "variantName": variant + ("AndroidTest" if test else ""),
                "elements": [{"type": "SINGLE", "outputFile": apk.name}],
            }), encoding="utf-8")
            runner = ('<instrumentation android:name="androidx.test.runner.AndroidJUnitRunner" '
                      'android:targetPackage="dev.codetern.qa"/>') if test else ""
            self.manifests[apk] = (f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                                   f'package="{package}">{runner}</manifest>')
            paths.append(apk)
        return paths

    def manifest(self, cmd, **kwargs):
        self.assertEqual(cmd[:3], ["apkanalyzer", "manifest", "print"])
        return self.manifests[Path(cmd[3])]

    def refused(self):
        with self.assertRaises(SystemExit):
            qa.install_qa_debug(self.adb)
        self.run_command.assert_not_called()

    def test_physical_or_malformed_serial_rejected(self):
        for serial in ("physical-device", "emulator-", "emulator-5554-other", "host:5555"):
            with self.assertRaises(SystemExit):
                qa.emulator_adb(serial)
        self.assertEqual(qa.emulator_adb("emulator-5554")[1:], self.adb[1:])
        self.run_command.assert_not_called()

    def test_verified_pair_is_the_only_install_and_clear_target(self):
        qa.install_qa_debug(self.adb)
        self.assertEqual([call.args[0] for call in self.run_command.call_args_list], [
            self.adb + ["install", "-r", str(self.app)],
            self.adb + ["install", "-r", str(self.test)],
            self.adb + ["shell", "pm", "clear", "dev.codetern.qa"],
        ])
        self.assertEqual(qa.QA_INSTRUMENTATION, "dev.codetern.qa.test/androidx.test.runner.AndroidJUnitRunner")

    def test_release_pair_requires_release_manifests_too(self):
        app, test = self.outputs("release")
        self.assertEqual(qa.check_qa_apks("release"), (app, test))
        self.manifests[test] = self.manifests[test].replace('targetPackage="dev.codetern.qa"', 'targetPackage="dev.codetern.app"')
        with self.assertRaises(SystemExit):
            qa.check_qa_apks("release")
        self.run_command.assert_not_called()

    def test_wrong_metadata_cannot_select_any_other_app_or_test_apk(self):
        for path in (self.app, self.test):
            metadata = path.with_name("output-metadata.json")
            original = metadata.read_text(encoding="utf-8")
            for changes in [
                {"applicationId": "dev.remotegpt.preview"},
                {"applicationId": "dev.remotegpt.app"},
                {"applicationId": "dev.codetern.app"},
                {"applicationId": "dev.codetern.local"},
                {"applicationId": "dev.codetern.app.test"},
                {"variantName": "release"},
                {"elements": [{"type": "SINGLE", "outputFile": "../" + path.name}]},
                {"elements": [{"type": "SINGLE", "outputFile": path.name}] * 2},
                {"elements": []},
            ]:
                with self.subTest(path=path, changes=changes):
                    metadata.write_text(json.dumps(dict(json.loads(original), **changes)), encoding="utf-8")
                    self.refused()
            metadata.write_text(original, encoding="utf-8")

    def test_stale_apk_or_wrong_instrumentation_rejected_before_first_install(self):
        for path, before, after in [
            (self.app, "dev.codetern.qa", "dev.remotegpt.app"),
            (self.test, "dev.codetern.qa.test", "dev.codetern.app.test"),
            (self.test, 'targetPackage="dev.codetern.qa"', 'targetPackage="dev.remotegpt.preview"'),
            (self.test, "AndroidJUnitRunner", "AnotherRunner"),
            (self.test, "instrumentation", "activity"),
            (self.test, "<manifest", "<broken"),
        ]:
            with self.subTest(after=after):
                original = self.manifests[path]
                self.manifests[path] = original.replace(before, after)
                self.refused()
                self.manifests[path] = original

    def test_no_fallback_when_analyzer_or_apk_is_missing(self):
        with patch("qa_apks.subprocess.check_output", side_effect=FileNotFoundError):
            self.refused()
        self.test.rename(self.test.with_suffix(".missing"))
        self.refused()


if __name__ == "__main__":
    unittest.main()
