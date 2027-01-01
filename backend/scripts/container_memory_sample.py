"""Docker メモリの合計だけを上限付きで観測する。"""
import datetime
from decimal import Decimal
import os
import re
import selectors
import subprocess
import time

LIMIT = 65536
UNITS = {'B': 1, 'kB': 1000, 'MB': 1000**2, 'GB': 1000**3, 'TB': 1000**4,
         'KiB': 1024, 'MiB': 1024**2, 'GiB': 1024**3, 'TiB': 1024**4}
LINE = re.compile(rb'\s*(\d+(?:\.\d+)?)\s*(B|kB|MB|GB|TB|KiB|MiB|GiB|TiB)\s*/\s*\d+(?:\.\d+)?\s*(?:B|kB|MB|GB|TB|KiB|MiB|GiB|TiB)\s*')


def sample(executable='docker', timeout=5):
    try:
        process = subprocess.Popen([executable, 'stats', '--no-stream', '--format', '{{.MemUsage}}'],
                                   stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    except FileNotFoundError:
        return 'missing', -1, -1
    except OSError:
        return 'unavailable', -1, -1
    data = bytearray()
    deadline = time.monotonic() + timeout
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not selector.select(remaining):
                    return 'timeout', -1, -1
                part = os.read(process.stdout.fileno(), 8192)
                if not part:
                    break
                data.extend(part)
                if len(data) > LIMIT:
                    return 'limit', -1, -1
        try:
            code = process.wait(timeout=max(0.001, deadline - time.monotonic()))
        except subprocess.TimeoutExpired:
            return 'timeout', -1, -1
        if code:
            return 'failed', -1, -1
        lines = data.splitlines()
        if not lines:
            return 'empty', 0, 0
        total = 0
        for line in lines:
            match = LINE.fullmatch(line)
            if not match:
                return 'invalid', -1, -1
            total += int(Decimal(match.group(1).decode()) * UNITS[match.group(2).decode()])
        return 'success', len(lines), total
    finally:
        if process.poll() is None:
            try:
                process.kill()
            except ProcessLookupError:
                pass
        process.wait()
        process.stdout.close()


def emit(timeout=5):
    try:
        outcome, count, total = sample(timeout=timeout) if timeout > 0 else ('timeout', -1, -1)
    except Exception:
        outcome, count, total = 'unavailable', -1, -1
    line = '[ci-container-memory] timestamp=%s outcome=%s count=%d bytes=%d\n' % (
        datetime.datetime.now(datetime.timezone.utc).isoformat(), outcome, count, total)
    print(line, end='', flush=True)
    try:
        os.write(3, line.encode())
    except OSError:
        pass
