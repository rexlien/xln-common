"""Controlled runner cleanup regression; never launches Gradle, Docker or a network client."""
import argparse
import json
import os
import pathlib
import selectors
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest


def process_record(pid):
    result = subprocess.run(
        ['ps', '-p', str(pid), '-o', 'pid=,ppid=,pgid=,lstart=,stat=,command='],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=2, check=False)
    if result.returncode not in (0, 1):
        raise AssertionError(f'Cannot inspect fixture PID {pid}: {result.stderr}')
    fields = result.stdout.strip().split(None, 9)
    if not fields:
        return None
    if len(fields) != 10:
        raise AssertionError(f'Incomplete process metadata: {result.stdout}')
    return {'pid': int(fields[0]), 'ppid': int(fields[1]), 'pgid': int(fields[2]),
            'started': ' '.join(fields[3:8]), 'state': fields[8], 'command': fields[9]}


def still_running(record):
    current = process_record(record['pid'])
    return (current is not None and current['started'] == record['started']
            and current['command'] == record['command'] and not current['state'].startswith('Z'))


def read_line(process, timeout):
    with selectors.DefaultSelector() as selector:
        selector.register(process.stdout, selectors.EVENT_READ)
        if not selector.select(timeout):
            raise AssertionError('Fixture readiness handshake timed out')
        line = process.stdout.readline()
        if not line:
            raise AssertionError(f'Fixture exited before readiness: exit={process.poll()}')
        return line


def fixture(role, root):
    (root / f'{role}.pid').write_text(str(os.getpid()))
    if role in ('daemon', 'worker', 'control'):
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
    if role in ('worker', 'control'):
        print(json.dumps({role: os.getpid()}), flush=True)
    else:
        child_role = 'daemon' if role == 'launcher' else 'worker'
        child = subprocess.Popen(
            [sys.executable, str(pathlib.Path(__file__).resolve()), '--fixture-role', child_role,
             '--fixture-root', str(root)], start_new_session=True,
            stdout=subprocess.PIPE, text=True)
        ready = json.loads(read_line(child, 5))
        ready[role] = os.getpid()
        print(('READY ' if role == 'launcher' else '') + json.dumps(ready), flush=True)
    while True:
        signal.pause()


class DetachedGradleCleanupTest(unittest.TestCase):
    def test_sigterm_stops_owned_detached_daemon_and_worker_only(self):
        runner = control = None
        records = {}
        with tempfile.TemporaryDirectory(prefix='xln-runner-cleanup-') as directory:
            root = pathlib.Path(directory)
            runner_path = root / 'src/test/build/run-gradle.py'
            runner_path.parent.mkdir(parents=True)
            shutil.copyfile(pathlib.Path(__file__).with_name('run-gradle.py'), runner_path)
            fake_gradlew = root / 'gradlew'
            fake_gradlew.write_text(
                f'#!{sys.executable}\nimport runpy\n'
                f'runpy.run_path({str(pathlib.Path(__file__).resolve())!r}, run_name="__main__")\n')
            fake_gradlew.chmod(0o700)
            log = root / 'runner.log'
            try:
                control = subprocess.Popen(
                    [sys.executable, str(pathlib.Path(__file__).resolve()), '--fixture-role', 'control',
                     '--fixture-root', str(root)], start_new_session=True,
                    stdout=subprocess.PIPE, text=True)
                control_ready = json.loads(read_line(control, 5))
                records['control'] = process_record(control_ready['control'])
                runner = subprocess.Popen(
                    [sys.executable, str(runner_path), '--log', str(log),
                     '--fixture-role', 'launcher', '--fixture-root', str(root)],
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
                ready_line = read_line(runner, 10)
                self.assertTrue(ready_line.startswith('READY '), ready_line)
                ready = json.loads(ready_line.removeprefix('READY '))
                for role, pid in ready.items():
                    records[role] = process_record(pid)
                    self.assertIsNotNone(records[role], f'{role} must be live before interruption')
                self.assertEqual(records['launcher']['pid'], records['daemon']['ppid'])
                self.assertEqual(records['daemon']['pid'], records['worker']['ppid'])
                self.assertEqual(records['daemon']['pid'], records['daemon']['pgid'])
                self.assertEqual(records['worker']['pid'], records['worker']['pgid'])
                self.assertNotEqual(records['launcher']['pgid'], records['daemon']['pgid'])
                runner.send_signal(signal.SIGTERM)
                remainder, _ = runner.communicate(timeout=20)
                print(ready_line + remainder, end='', flush=True)
                self.assertEqual(143, runner.returncode, 'SIGTERM must retain the user-stop exit code')
                self.assertIn(ready_line, log.read_text(), 'Whole direct output must be preserved in the log')
                self.assertTrue(still_running(records['control']), 'Unrelated process must survive cleanup')
                survivors = [role for role in ('launcher', 'daemon', 'worker') if still_running(records[role])]
                self.assertEqual([], survivors, f'Owned processes survived runner exit: {survivors}')
            finally:
                if runner is not None and runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                # Recover only this fixture's exact command/start identities, including setup failures.
                for role in ('launcher', 'daemon', 'worker', 'control'):
                    pid_file = root / f'{role}.pid'
                    if role not in records and pid_file.exists():
                        record = process_record(int(pid_file.read_text()))
                        if record is not None and str(root) in record['command']:
                            records[role] = record
                for record in records.values():
                    if record is not None and still_running(record):
                        try:
                            os.kill(record['pid'], signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                if control is not None:
                    control.wait(timeout=5)
                deadline = time.monotonic() + 5
                survivors = [record for record in records.values() if record is not None and still_running(record)]
                while survivors and time.monotonic() < deadline:
                    time.sleep(0.05)
                    survivors = [record for record in survivors if still_running(record)]
                self.assertEqual([], survivors, 'The controlled test must leave no fixture process behind')
                for process in (runner, control):
                    if process is not None and process.stdout is not None:
                        process.stdout.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--fixture-role', choices=('launcher', 'daemon', 'worker', 'control'))
    parser.add_argument('--fixture-root', type=pathlib.Path)
    args = parser.parse_args()
    if args.fixture_role:
        fixture(args.fixture_role, args.fixture_root)
    else:
        unittest.main(argv=[sys.argv[0]], verbosity=2)
