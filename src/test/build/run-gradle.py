"""Run a scoped Gradle check with a direct-output 30-second silence deadline."""
import os
import pathlib
import re
import selectors
import signal
import subprocess
import sys
import time

root = pathlib.Path(__file__).resolve().parents[3]
arguments = sys.argv[1:]
log = None
compact = False
while arguments and arguments[0] in ['--log', '--compact']:
    option = arguments.pop(0)
    if option == '--compact':
        compact = True
    else:
        log_path = pathlib.Path(arguments.pop(0))
        log_path.parent.mkdir(parents=True, exist_ok=True)
        log = log_path.open('w')
java_home = subprocess.check_output(['/usr/libexec/java_home', '-v', '17'], text=True).strip()
environment = os.environ.copy()
environment['JAVA_HOME'] = java_home
environment['PATH'] = java_home + '/bin:' + environment.get('PATH', '')
process = None
selector = selectors.DefaultSelector()
started = last_output = time.monotonic()
buffer = b''
termination_requested = None


class OwnedGradleProcesses:
    """Remember this launcher's descendants before a detached daemon is reparented."""

    def __init__(self, launcher):
        self.launcher = launcher
        self.identities = {}

    def capture(self):
        result = subprocess.run(
            ['ps', '-axo', 'pid=,ppid=,lstart=,stat='], text=True,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=2, check=True)
        processes = {}
        for line in result.stdout.splitlines():
            fields = line.split()
            if len(fields) != 8:
                raise RuntimeError('Incomplete process metadata while tracking owned Gradle descendants')
            processes[int(fields[0])] = (int(fields[1]), tuple(fields[2:7]), fields[7])
        launcher = processes.get(self.launcher.pid)
        # An unreaped direct child cannot have its PID reused.
        if launcher is not None and self.launcher.returncode is None:
            self.identities.setdefault(self.launcher.pid, launcher[1])
        owned = {pid for pid, identity in self.identities.items()
                 if pid in processes and processes[pid][1] == identity}
        while True:
            children = {pid for pid, record in processes.items() if record[0] in owned}
            new_children = children - owned
            if not new_children:
                break
            for pid in new_children:
                self.identities[pid] = processes[pid][1]
            owned.update(new_children)
        return {pid for pid in owned if not processes[pid][2].startswith('Z')}

    def signal(self, signum):
        # Refresh and check start identities immediately before every signal batch.
        live = self.capture()
        for pid in live:
            try:
                os.kill(pid, signum)
            except ProcessLookupError:
                pass
        return live

    def wait_for_exit(self, timeout):
        deadline = time.monotonic() + timeout
        while True:
            live = self.capture()
            if not live or time.monotonic() >= deadline:
                return live
            time.sleep(0.1)


owned_processes = None


def emit(data):
    value = data.decode('utf-8', errors='replace')
    value = re.sub(r'(?i)(password|passwd|token|secret|gpr\.key|authorization)(\s*[=:]\s*)[^\s,;]+', r'\1\2[REDACTED]', value)
    value = re.sub(r'(https?://)[^/\s:@]+:[^/\s@]+@', r'\1[REDACTED]@', value)
    if log:
        log.write(value)
        log.flush()
    if compact and re.match(r'^(?:[| \t]*[+\\]---|\|)', value):
        return
    print(value, end='', flush=True)


def stop_gradle():
    try:
        owned_processes.signal(signal.SIGTERM)
        if owned_processes.wait_for_exit(5):
            owned_processes.signal(signal.SIGKILL)
        survivors = owned_processes.wait_for_exit(5)
        if survivors:
            raise RuntimeError(f'Owned Gradle processes survived cleanup: {sorted(survivors)}')
        process.wait(timeout=5)
    except BaseException:
        # If process inspection fails, the still-live direct child proves ownership
        # of its original session. Surface the error; never guess detached ownership.
        if process.poll() is None:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=5)
        raise


def interrupted(signum, frame):
    global termination_requested
    termination_requested = signum


for termination_signal in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
    signal.signal(termination_signal, interrupted)

completed = False
try:
    if termination_requested is not None:
        sys.exit(128 + termination_requested)
    process = subprocess.Popen(['./gradlew', *arguments], cwd=root, env=environment,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
    owned_processes = OwnedGradleProcesses(process)
    owned_processes.capture()
    selector.register(process.stdout, selectors.EVENT_READ)
    while selector.get_map():
        owned_processes.capture()
        if termination_requested is not None:
            sys.exit(128 + termination_requested)
        events = selector.select(timeout=0.1)
        if not events and time.monotonic() - last_output >= 30:
            if buffer:
                emit(buffer)
            emit(b'\nSTOP: no stdout/stderr for 30 seconds; terminating Gradle.\n')
            sys.exit(124)
        for key, _ in events:
            chunk = os.read(key.fileobj.fileno(), 65536)
            if not chunk:
                selector.unregister(key.fileobj)
                if buffer:
                    emit(buffer)
                    buffer = b''
                continue
            last_output = time.monotonic()
            buffer += chunk
            lines = buffer.split(b'\n')
            buffer = lines.pop()
            for line in lines:
                emit(line + b'\n')
    if termination_requested is not None:
        sys.exit(128 + termination_requested)
    code = process.wait(timeout=5)
    completed = True
    emit(f'Gradle exit={code}; elapsed={time.monotonic() - started:.1f}s\n'.encode())
finally:
    try:
        if process is not None:
            for termination_signal in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
                signal.signal(termination_signal, signal.SIG_IGN)
            stop_gradle()
            if not completed:
                emit(b'Owned Gradle processes terminated before runner exit.\n')
    finally:
        selector.close()
        if log:
            log.close()
sys.exit(code)
