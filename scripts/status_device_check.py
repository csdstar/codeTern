#!/usr/bin/env python3
"""Verify unopened-session status sync on a disposable emulator with local SSH/model fixtures."""
import contextlib
import getpass
import http.server
import json
import os
from pathlib import Path
import secrets
import select
import socket
import socketserver
import subprocess
import threading
import time
from probe import ModelFixture
from ssh_fixture import completed_fixture_thread, servers
from qa_apks import QA_INSTRUMENTATION, QA_PACKAGE, emulator_adb, install_qa_debug


class DelayedAnswer(ModelFixture):
    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get('Content-Length', '0')))
        if self.headers.get('Content-Encoding') == 'zstd':
            import zstandard
            raw = zstandard.ZstdDecompressor().decompress(raw)
        body = json.loads(raw)
        user = next((i for i in reversed(body.get('input', [])) if i.get('role') == 'user'), {})
        if any('Stream sync fixture' in part.get('text', '') for part in user.get('content', []) if isinstance(part, dict)):
            self.stream_answer()
            return
        time.sleep(20)
        rid = 'resp_status_' + secrets.token_hex(4)
        item = {'id': 'msg_' + rid, 'type': 'message', 'role': 'assistant', 'status': 'completed',
                'content': [{'type': 'output_text', 'text': 'Local status sync fixture completed.', 'annotations': []}]}
        events = [
            {'type': 'response.created', 'response': {'id': rid, 'status': 'in_progress'}},
            {'type': 'response.output_item.added', 'output_index': 0, 'item': item},
            {'type': 'response.output_item.done', 'output_index': 0, 'item': item},
            {'type': 'response.completed', 'response': {'id': rid, 'status': 'completed', 'output': [item],
                'usage': {'input_tokens': 1, 'output_tokens': 1, 'total_tokens': 2}}},
        ]
        data = ''.join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def stream_answer(self):
        rid = 'resp_stream_' + secrets.token_hex(4)
        item = {'id': 'msg_' + rid, 'type': 'message', 'role': 'assistant', 'status': 'in_progress', 'content': []}
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Connection', 'close')
        self.end_headers()
        self.close_connection = True

        def emit(event):
            self.wfile.write(f"event: {event['type']}\ndata: {json.dumps(event)}\n\n".encode())
            self.wfile.flush()

        emit({'type': 'response.created', 'response': {'id': rid, 'status': 'in_progress'}})
        emit({'type': 'response.output_item.added', 'output_index': 0, 'item': item})
        emit({'type': 'response.content_part.added', 'output_index': 0, 'item_id': item['id'], 'content_index': 0,
              'part': {'type': 'output_text', 'text': '', 'annotations': []}})
        text = ''
        for i in range(640):
            delta = f'SYNC_{i:03d}\n'
            text += delta
            emit({'type': 'response.output_text.delta', 'output_index': 0, 'item_id': item['id'], 'content_index': 0, 'delta': delta})
            time.sleep(.025)
        item.update(status='completed', content=[{'type': 'output_text', 'text': text, 'annotations': []}])
        emit({'type': 'response.output_item.done', 'output_index': 0, 'item': item})
        emit({'type': 'response.completed', 'response': {'id': rid, 'status': 'completed', 'output': [item],
              'usage': {'input_tokens': 1, 'output_tokens': 640, 'total_tokens': 641}}})


@contextlib.contextmanager
def delayed_model(fixture):
    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), DelayedAnswer) as model:
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            yield model, fixture["ports"][-1]
        finally:
            model.shutdown()


@contextlib.contextmanager
def reader_link(port):
    """Cut only the reader's SSH stream. The second stream carries the test barriers."""
    online = threading.Event()
    online.set()
    lock = threading.Lock()
    first = None
    dropped = False
    totals = {"open": 0, "reconnect": 0}

    class Relay(socketserver.BaseRequestHandler):
        def handle(self):
            nonlocal first
            with lock:
                # Count only encrypted stream lengths, excluding the barrier connection.
                phase = "reconnect" if dropped else None
                if first is None:
                    first, phase = self.request, "open"
            if not online.wait(30):
                return
            with socket.create_connection(("127.0.0.1", port)) as remote:
                streams = {self.request: remote, remote: self.request}
                try:
                    while True:
                        for source in select.select(list(streams), [], [])[0]:
                            data = source.recv(65536)
                            if not data:
                                return
                            streams[source].sendall(data)
                            if phase:
                                with lock:
                                    totals[phase] += len(data)
                except ConnectionError:
                    return  # A dropped stream is part of this test.

    def disconnect():
        nonlocal dropped
        with lock:
            if first is None or dropped:
                raise RuntimeError("No active test reader")
            dropped = True
            online.clear()
            first.shutdown(socket.SHUT_RDWR)

    def report():
        with lock:
            print("Reader SSH bytes including setup", dict(totals), flush=True)

    with socketserver.ThreadingTCPServer(("127.0.0.1", 0), Relay) as relay:
        relay.daemon_threads = True
        task = threading.Thread(target=relay.serve_forever, daemon=True)
        task.start()
        try:
            yield relay.server_address[1], disconnect, online.set, report
        finally:
            online.set()
            relay.shutdown()
            task.join()


@contextlib.contextmanager
def writer_model(fixture):
    """A second process owns the thread. Only its private SSH fixture can advance the gates."""
    from concurrent.futures import ThreadPoolExecutor
    from codex_fixture import require_fixture
    from saved_turn_probe import Stdio, completed, model_server, reply, start_saved_turn

    require_fixture(fixture['codex'])
    if not __debug__:
        raise RuntimeError('Saved-turn checks require Python assertions')
    root, data = Path(fixture['root']), Path(fixture['codex_data'])
    if data.resolve() != Path(fixture['codex']).resolve().parent / 'data':
        raise RuntimeError('Unexpected test home')
    stop = threading.Event()

    def wait_for(name):
        deadline = time.monotonic() + 60
        while not (root / name).is_file():
            if stop.wait(0.1) or time.monotonic() >= deadline:
                raise RuntimeError(f'Emulator did not reach {name}')

    def serve(model):
        wait_for('observer-ready')
        archived = completed_fixture_thread(fixture, separate_provider=True)
        (root / 'observer-provider').write_text(archived, encoding='ascii')
        provider = dict(name='Local', base_url=f'http://127.0.0.1:{model.server_port}/v1',
                        wire_api='responses', requires_openai_auth=False, supports_websockets=False)
        with contextlib.closing(Stdio(fixture['codex'], data)) as writer:
            thread, ids = start_saved_turn(
                writer, root, model, modelProvider="remote_gpt_status_fixture", sandbox="read-only",
                config={"model_providers.remote_gpt_status_fixture": provider})
            (root / 'thread.tmp').write_text(thread, encoding='ascii')
            (root / 'thread.tmp').rename(root / 'observer-thread')
            wait_for('observer-first')
            model.release[8].set()
            reply(writer, thread, ids[-1], 8)
            assert model.reached.get(timeout=20) == 9
            wait_for('observer-second')
            disconnect()
            wait_for('observer-offline')
            model.release[9].set()
            completed(writer, ids[-1])
            reconnect()
            wait_for('observer-final')
            report()
            assert model.requests == 10 and model.reached.empty()
        (root / 'observer-released').touch()

    with reader_link(fixture["ports"][-1]) as (port, disconnect, reconnect, report), \
            model_server() as model, ThreadPoolExecutor(max_workers=1) as worker:
        task = worker.submit(serve, model)
        try:
            yield model, port
            task.result(timeout=10)
        finally:
            stop.set()
            for gate in model.release.values():
                gate.set()


def main():
    serial = os.environ.get('ANDROID_SERIAL', 'emulator-5570')
    adb = emulator_adb(serial)
    install_qa_debug(adb)
    case = os.environ.get('DEVICE_TEST_CLASS', 'dev.remotegpt.app.SessionStatusDeviceTest')
    observer = case.split('#')[0] == 'dev.remotegpt.app.WriterSyncDeviceTest'
    with servers(model_provider="remote_gpt_status_fixture") as fixture, \
            (writer_model(fixture) if observer else delayed_model(fixture)) as (model, port):
        subprocess.run(adb + ['shell', 'run-as', QA_PACKAGE, 'mkdir', '-p', 'files'], check=True)
        subprocess.run(adb + ['shell', 'run-as', QA_PACKAGE, 'sh', '-c', "'cat > files/device-test-key'"],
                       input=Path(fixture['encrypted_ed25519']).read_bytes(), check=True)
        try:
            subprocess.run(adb + ['reverse', f'tcp:{port}', f'tcp:{port}'], check=True)
            result = subprocess.run(adb + ['shell', 'am', 'instrument', '-w', '-r',
                '-e', 'class', case,
                '-e', 'statusFixturePort', str(model.server_port),
                '-e', 'fixtureRoot', fixture['root'], '-e', 'sshPort', str(port), '-e', 'sshHost', '127.0.0.1',
                '-e', 'sshUser', getpass.getuser(), '-e', 'fingerprint', fixture['fingerprint'],
                '-e', 'codexPath', fixture["codex"], QA_INSTRUMENTATION],
                text=True, capture_output=True, timeout=180)
            print(result.stdout, flush=True)
            if result.returncode or 'FAILURES!!!' in result.stdout or 'OK (1 test)' not in result.stdout or \
                    'INSTRUMENTATION_STATUS_CODE: 0' not in result.stdout:
                raise SystemExit('Status synchronization verification failed')
        finally:
            subprocess.run(adb + ['reverse', '--remove', f'tcp:{port}'], check=False)
            subprocess.run(adb + ['shell', 'run-as', QA_PACKAGE, 'rm', '-f', 'files/device-test-key'], check=False)


if __name__ == '__main__':
    main()
