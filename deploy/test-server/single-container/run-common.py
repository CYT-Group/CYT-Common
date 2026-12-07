import json
from pathlib import Path
import signal
import subprocess
from time import sleep


def main():
    spec = json.loads(Path('/run/cyt-common/legacy.json').read_text())
    children = []
    stopping = False

    def request_stop(_signum, _frame):
        nonlocal stopping
        stopping = True

    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, request_stop)

    try:
        children.append(subprocess.Popen(['/opt/java/openjdk/bin/java', '-jar', '/app/app.jar']))
        children.append(subprocess.Popen(spec['command'], env=spec['environment']))
        while not stopping:
            for child in children:
                result = child.poll()
                if result is not None:
                    return result or 1
            sleep(0.2)
        return 0
    finally:
        for child in children:
            if child.poll() is None:
                child.terminate()
        for child in children:
            try:
                child.wait(timeout=12)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


if __name__ == '__main__':
    raise SystemExit(main())
