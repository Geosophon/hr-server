import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import unittest


class StartupScriptTest(unittest.TestCase):
    def run_start(self, meeting_value=None):
        source = Path(__file__).resolve().parents[2] / 'scripts/cmd.sh'
        with tempfile.TemporaryDirectory(prefix='hr-startup-test-') as directory:
            root = Path(directory)
            jar = root / 'synthetic.jar'
            jar.touch()
            arguments = root / 'arguments.json'
            pid_file = root / 'pid'
            java = root / 'java'
            java.write_text(f'#!{sys.executable}\nimport json,os,sys,time\nfrom pathlib import Path\nPath({str(pid_file)!r}).write_text(str(os.getpid()))\nPath({str(arguments)!r}).write_text(json.dumps(sys.argv[1:]))\ntime.sleep(30)\n')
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
            if meeting_value is not None:
                environment['HR_MEETING_ENABLED'] = meeting_value
            result = subprocess.run(['bash', str(script), 'startNoLog'], env=environment, text=True, encoding='utf-8', errors='replace', capture_output=True, timeout=10)
            try:
                return result, json.loads(arguments.read_text()) if arguments.exists() else None
            finally:
                if pid_file.exists():
                    try:
                        os.kill(int(pid_file.read_text()), signal.SIGTERM)
                    except ProcessLookupError:
                        pass

    def test_deployment_enables_meetings_and_preserves_the_selected_environment(self):
        result, arguments = self.run_start()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('--hr.meeting.enabled=true', arguments)
        self.assertIn('--solon.env=fixture', arguments)
        self.assertIn('自动会议：true', result.stdout)

    def test_explicit_false_remains_a_maintenance_override(self):
        result, arguments = self.run_start('false')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('--hr.meeting.enabled=false', arguments)
        self.assertIn('自动会议：false', result.stdout)

    def test_invalid_switch_never_starts_a_process(self):
        result, arguments = self.run_start('invalid')
        self.assertNotEqual(result.returncode, 0)
        self.assertIsNone(arguments)
        self.assertIn('只允许 true 或 false', result.stderr)


if __name__ == '__main__':
    unittest.main()
