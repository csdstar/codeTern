import io
import unittest
from cleanup_test_threads import identified
from codex_fixture import require_fixture
from ssh_fixture import ALL_SSH_CASES, NON_PTY_CASES, TRANSPORT_CASES, jvm_selectors, verify_transport_report


class FixtureSafetyTest(unittest.TestCase):
    def test_default_ssh_run_still_selects_every_integration_test(self):
        self.assertEqual(jvm_selectors(None), ["--tests", "*SshIntegrationTest"])
        self.assertEqual(jvm_selectors(TRANSPORT_CASES).count("--tests"), 5)

    def test_transport_report_rejects_skips_and_partial_selection(self):
        cases = ['SFTP uploads', 'SFTP creates', 'project PTY starts',
                 'wrong private key passphrase', 'host key rejection']

        def report(names, tag=""):
            body = ''.join(f'<testcase name="{name} example()">{tag}</testcase>' for name in names)
            return io.StringIO(f'<testsuite>{body}</testsuite>')

        verify_transport_report(report(cases), TRANSPORT_CASES)
        no_pty = [name for name in cases if 'PTY' not in name]
        verify_transport_report(report(no_pty), NON_PTY_CASES)
        with self.assertRaises(RuntimeError):
            verify_transport_report(report(no_pty), TRANSPORT_CASES)
        for invalid in [report(cases[:-1]), report(cases, "<skipped/>"), report(cases, "<failure/>"),
                        report(cases[:-1] + ["unrelated"])]:
            with self.assertRaises(RuntimeError):
                verify_transport_report(invalid, TRANSPORT_CASES)

    def test_full_ssh_run_must_exercise_lost_ack_and_all_transport_cases(self):
        def report(exclude=None, skip=None):
            body = ''.join(f'<testcase name="{name.rstrip("*")}()">' +
                           ('<skipped/>' if name == skip else '') + '</testcase>'
                           for name in ALL_SSH_CASES if name != exclude)
            return io.StringIO(f'<testsuite>{body}</testsuite>')

        verify_transport_report(report(), ALL_SSH_CASES)
        for test in ("lost permission acknowledgement*", "project PTY starts*"):
            with self.assertRaises(RuntimeError):
                verify_transport_report(report(exclude=test), ALL_SSH_CASES)
            with self.assertRaises(RuntimeError):
                verify_transport_report(report(skip=test), ALL_SSH_CASES)

    def test_tmp_alone_never_identifies_a_test(self):
        row = dict(cwd='/tmp', model_provider='openai', archived=1, first_user_message='', tokens_used=0)
        self.assertFalse(identified(row))
        row['cwd'] = '/tmp/my-real-project'
        self.assertFalse(identified(row))

    def test_empty_probe_requires_empty_archived_record(self):
        row = dict(cwd='/tmp/remote-gpt-create-check-abc', model_provider='openai', archived=1,
                   first_user_message='', tokens_used=0)
        self.assertTrue(identified(row))
        self.assertFalse(identified(dict(row, archived=0)))
        self.assertFalse(identified(dict(row, first_user_message='Real work')))
        self.assertFalse(identified(dict(row, tokens_used=1)))

    def test_provider_must_be_exact_and_location_must_be_temporary(self):
        row = dict(cwd='/tmp/remote-gpt-ssh-abc', model_provider='remote_gpt_status_fixture', archived=1,
                   first_user_message='Return the local status fixture response.', tokens_used=1)
        self.assertTrue(identified(row))
        self.assertFalse(identified(dict(row, cwd='/home/user/project')))
        self.assertFalse(identified(dict(row, model_provider='remote_gpt_custom')))

    def test_mutating_probe_rejects_the_normal_cli(self):
        with self.assertRaises(RuntimeError):
            require_fixture('codex')


if __name__ == '__main__':
    unittest.main()
