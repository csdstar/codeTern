#!/usr/bin/env python3
"""Isolated unprivileged OpenSSH fixtures. Never changes ~/.ssh or system sshd."""
import argparse
import contextlib
from fnmatch import fnmatchcase
import getpass
import http.server
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
import threading
from xml.etree import ElementTree
from codex_fixture import isolated_codex, require_fixture


NON_PTY_CASES = ("SFTP uploads*", "SFTP creates*", "wrong private key passphrase*", "host key rejection*")
TRANSPORT_CASES = NON_PTY_CASES + ("project PTY starts*",)
ALL_SSH_CASES = TRANSPORT_CASES + (
    "two SSH hops carry*", "lost permission acknowledgement*", "missing custom control socket*",
    "default socket setup*", "PTY can run commands*", "encrypted OpenSSH Ed25519*",
)


def jvm_selectors(cases):
    if cases is None:
        return ["--tests", "*SshIntegrationTest"]
    # Only tests which do not call version(), bootstrap or the control socket.
    return [arg for case in cases for arg in ("--tests", "*SshIntegrationTest." + case)]


def verify_transport_report(report, expected):
    # Gradle can succeed when one selector no longer matches or a fixture was skipped.
    cases = ElementTree.parse(report).getroot().findall("testcase")
    names = [case.get("name", "") for case in cases]
    if (not expected or len(cases) != len(expected)
            or any(case.find(tag) is not None for case in cases for tag in ("skipped", "failure", "error"))
            or any(sum(fnmatchcase(name, pattern) for name in names) != 1 for pattern in expected)):
        raise RuntimeError("Expected every selected SSH integration test to run and pass exactly once")


def completed_fixture_thread(fixture, *, separate_provider=False):
    """Persist a loopback turn on the test daemon, or a temporary provider only stdio knows."""
    require_fixture(fixture["codex"])
    from history_benchmark import LocalResponse
    from probe import Client
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), LocalResponse) as mock:
        threading.Thread(target=mock.serve_forever, daemon=True).start()
        try:
            provider = dict(name="Isolated test", base_url=f"http://127.0.0.1:{mock.server_port}/v1",
                            wire_api="responses", requires_openai_auth=False, supports_websockets=False)
            if separate_provider:
                from saved_turn_probe import Stdio
                name = "other_fixture"
                server = Stdio(fixture["codex"], Path(fixture["codex_data"]))
            else:
                # Keep the daemon's configured provider ID for permission checks after cold resume.
                name = "fixture_offline"
                server = Client([fixture["codex"], "app-server", "proxy"])
            with contextlib.closing(server) as client:
                thread = client.request("thread/start", dict(
                    cwd=fixture["root"], modelProvider=name, model="gpt-5",
                    approvalPolicy="on-request", sandbox="read-only" if separate_provider else "workspace-write",
                    config={f"model_providers.{name}": provider}))["thread"]["id"]
                turn = client.request("turn/start", dict(
                    threadId=thread, input=[dict(type="text", text="Offline permission check")]))["turn"]["id"]
                saved = client.wait(lambda e: e.get("method") == "turn/completed"
                                    and e["params"]["threadId"] == thread, timeout=30)["params"]["turn"]
                if saved["id"] != turn or saved["status"] != "completed":
                    raise RuntimeError("Local fixture turn was not persisted")
                return thread
        finally:
            mock.shutdown()


@contextlib.contextmanager
def servers(model_provider="fixture_offline", *, transport_only=False):
    # Never resolve the user's codex from PATH in a transport-only run.
    service = (contextlib.nullcontext({"codex": "/bin/false", "data": None})
               if transport_only else isolated_codex(model_provider=model_provider))
    with service as codex, tempfile.TemporaryDirectory(prefix="remote-gpt-ssh-") as folder:
        root = Path(folder)
        key = root / "identity"
        host = root / "host"
        for path in (key, host):
            subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(path)], check=True)
        encrypted = {}
        authorized = Path(str(key) + ".pub").read_text()
        for name, kind, fmt in (("encrypted_ed25519", "ed25519", None), ("encrypted_rsa", "rsa", "PEM")):
            identity = root / name
            command = ["ssh-keygen", "-q", "-t", kind, "-N", "fixture-only-passphrase", "-f", str(identity)]
            if fmt: command += ["-m", fmt, "-b", "2048"]
            subprocess.run(command, check=True)
            authorized += Path(str(identity) + ".pub").read_text()
            encrypted[name] = str(identity)
        authorized_file = root / "authorized_keys"
        authorized_file.write_text(authorized)
        fingerprint = subprocess.check_output(["ssh-keygen", "-lf", str(host) + ".pub", "-E", "sha256"], text=True).split()[1]
        processes, ports = [], []
        try:
            for i in range(3):
                with socket.socket() as sock:
                    sock.bind(("127.0.0.1", 0))
                    port = sock.getsockname()[1]
                ports.append(port)
                config = root / f"sshd-{i}.conf"
                config.write_text(f"""Port {port}
ListenAddress 127.0.0.1
HostKey {host}
PidFile {root}/pid-{i}
AuthorizedKeysFile {authorized_file}
StrictModes no
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
AllowUsers {getpass.getuser()}
Subsystem sftp internal-sftp
LogLevel ERROR
""")
                log = root / f"sshd-{i}.log"
                process = subprocess.Popen([shutil.which("sshd"), "-D", "-f", str(config), "-E", str(log)])
                processes.append(process)
                for _ in range(100):
                    if process.poll() is not None:
                        raise RuntimeError(log.read_text())
                    try:
                        with socket.create_connection(("127.0.0.1", port), .1):
                            break
                    except OSError:
                        time.sleep(.05)
                else:
                    raise RuntimeError("OpenSSH fixture did not start")
            known = root / "known_hosts"
            public = (Path(str(host) + ".pub")).read_text().split()
            known.write_text("".join(f"[127.0.0.1]:{port} {public[0]} {public[1]}\n" for port in ports))
            config = root / "client.conf"
            config.write_text("".join(f"Host {name}\n HostName 127.0.0.1\n Port {port}\n" for name, port in zip(["jump1", "jump2", "target"], ports)) +
                              f"Host *\n User {getpass.getuser()}\n IdentityFile {key}\n IdentitiesOnly yes\n UserKnownHostsFile {known}\n StrictHostKeyChecking yes\n BatchMode yes\nHost target\n ProxyJump jump1,jump2\n")
            yield {"codex": codex["codex"], "codex_data": codex["data"], "root": str(root), "key": str(key), "ports": ports, "fingerprint": fingerprint, "config": str(config), **encrypted}
        finally:
            for process in processes:
                process.terminate()
            for process in processes:
                process.wait(timeout=5)


if __name__ == "__main__":
    import sys
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jvm", action="store_true", help="run Kotlin integration tests")
    parser.add_argument("--transport-only", action="store_true", help="run the SSH-only JVM subset without a Codex daemon")
    parser.add_argument("--no-pty", action="store_true", help="explicitly omit the PTY test from the transport-only subset")
    args = parser.parse_args()
    if args.transport_only and not args.jvm:
        parser.error("--transport-only requires --jvm")
    if args.no_pty and not args.transport_only:
        parser.error("--no-pty requires --jvm --transport-only")
    selected = None
    if args.transport_only:
        selected = NON_PTY_CASES if args.no_pty else TRANSPORT_CASES
        print(f"Running {len(selected)} SSH transport checks without Codex. "
              f"PTY coverage: {'excluded' if args.no_pty else 'included'}.", flush=True)
    with servers(transport_only=args.transport_only) as fixture:
        if args.jvm:
            env = os.environ.copy()
            env.update(SSH_FIXTURE_KEY=fixture["key"], SSH_FIXTURE_PORTS=",".join(map(str, fixture["ports"])),
                       SSH_FIXTURE_FINGERPRINT=fixture["fingerprint"], SSH_FIXTURE_USER=getpass.getuser(),
                       SSH_FIXTURE_ED25519=fixture["encrypted_ed25519"], SSH_FIXTURE_RSA=fixture["encrypted_rsa"],
                       SSH_FIXTURE_CODEX=fixture["codex"], SSH_FIXTURE_ROOT=fixture["root"])
            if not args.transport_only:
                env["SSH_FIXTURE_PERMISSION_THREAD"] = completed_fixture_thread(fixture)
            subprocess.run([os.environ.get("GRADLE_COMMAND", "./gradlew"), ":codex-client:test",
                            *jvm_selectors(selected), "--rerun" if args.transport_only else "--rerun-tasks"],
                           env=env, check=True)
            verify_transport_report("codex-client/build/test-results/test/TEST-dev.remotegpt.client.SshIntegrationTest.xml",
                                    selected or ALL_SSH_CASES)
        else:
            subprocess.run([sys.executable, "scripts/probe.py", "--ssh-config", fixture["config"], "--codex", fixture["codex"], "--exercise"], check=True)
            subprocess.run([sys.executable, "scripts/question_probe.py", "--ssh-config", fixture["config"], "--codex", fixture["codex"]], check=True)
