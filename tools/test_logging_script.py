import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import unittest


class LoggingScriptTest(unittest.TestCase):
    def run_start(self):
        source = Path(__file__).resolve().parents[2] / 'scripts/cmd.sh'
        with tempfile.TemporaryDirectory(prefix='hr-startup-test-') as directory:
            root = Path(directory)
            jar = root / 'synthetic.jar'
            jar.touch()
            (root / 'system.log').write_text('previous stdout\n')
            (root / 'error.log').write_text('previous stderr\n')
            arguments = root / 'arguments.json'
            pid_file = root / 'pid'
            java = root / 'java'
            java.write_text(f'#!{sys.executable}\nimport json,os,sys,time\nprint("new stdout",flush=True)\nprint("new stderr",file=sys.stderr,flush=True)\nfrom pathlib import Path\nPath({str(pid_file)!r}).write_text(str(os.getpid()))\nPath({str(arguments)!r}).write_text(json.dumps(sys.argv[1:]))\ntime.sleep(30)\n')
            java.chmod(0o700)
            # Prevent the fixture from looking at or stopping any real process.
            ps = root / 'ps'
            ps.write_text('#!/bin/sh\nexit 0\n')
            ps.chmod(0o700)
            script = root / 'cmd.sh'
            text = source.read_text().replace('/data/workspace/hr/hr-server.jar', str(jar))
            text = text.replace('/data/workspace/hr/logs/system.log', str(root / 'system.log'))
            text = text.replace('/data/workspace/hr/logs/err/system.log', str(root / 'error.log'))
            script.write_text(text.replace('/usr/share/java/jdk-21.0.8/bin/java', str(java)))
            environment = {**os.environ, 'PATH': str(root) + os.pathsep + os.environ['PATH'], 'SOLON_ENV': 'fixture'}
            environment.pop('HR_MEETING_ENABLED', None)
            result = subprocess.run(['bash', str(script), 'startNoLog'], env=environment, text=True, encoding='utf-8', errors='replace', capture_output=True, timeout=10)
            try:
                self.last_logs = ((root / 'system.log').read_text(), (root / 'error.log').read_text())
                return result, json.loads(arguments.read_text()) if arguments.exists() else None
            finally:
                if pid_file.exists():
                    try:
                        os.kill(int(pid_file.read_text()), signal.SIGTERM)
                    except ProcessLookupError:
                        pass

    def test_restart_appends_both_output_streams(self):
        result, _ = self.run_start()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('previous stdout', self.last_logs[0])
        self.assertIn('new stdout', self.last_logs[0])
        self.assertIn('previous stderr', self.last_logs[1])
        self.assertIn('new stderr', self.last_logs[1])

    def test_log_reads_both_streams_and_tolerates_a_missing_file(self):
        source = Path(__file__).resolve().parents[2] / 'scripts/cmd.sh'
        with tempfile.TemporaryDirectory(prefix='hr-log-test-') as directory:
            root = Path(directory)
            output, error = root / 'system.log', root / 'error.log'
            script = root / 'cmd.sh'
            text = source.read_text().replace('/data/workspace/hr/logs/system.log', str(output))
            script.write_text(text.replace('/data/workspace/hr/logs/err/system.log', str(error)))
            output.write_text('synthetic stdout\n')
            error.write_text('synthetic stderr\n')
            result = subprocess.run(['bash', str(script), 'log'], text=True, capture_output=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('synthetic stdout', result.stdout)
            self.assertIn('synthetic stderr', result.stdout)
            output.unlink()
            result = subprocess.run(['bash', str(script), 'log'], text=True, capture_output=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('synthetic stderr', result.stdout)
            error.unlink()
            result = subprocess.run(['bash', str(script), 'log'], text=True, capture_output=True, timeout=5)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('日志文件不存在', result.stderr)


if __name__ == '__main__':
    unittest.main()
