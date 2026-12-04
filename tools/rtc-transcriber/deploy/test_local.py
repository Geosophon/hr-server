"""Local deployment configuration regressions; no Docker daemon or business services."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import local


class LocalDeploymentTest(unittest.TestCase):
    def test_signal_only_vpn_binding_keeps_loopback_media_and_credentials(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.redirect_stdout(io.StringIO()):
            state = Path(directory)
            (state / 'tls').mkdir()
            (state / 'tls' / 'local.crt').write_text('existing-certificate')
            with patch.object(local, 'STATE', state):
                local.initialize('127.0.0.1')
                credentials = (state / 'credentials.json').read_bytes()
                original_config = (state / 'livekit.yaml').read_bytes()
                local.initialize('127.0.0.1', '10.0.0.215')
                self.assertEqual(credentials, (state / 'credentials.json').read_bytes())
                self.assertEqual(original_config, (state / 'livekit.yaml').read_bytes())
                self.assertIn('RTC_SIGNAL_BIND_IP=10.0.0.215\n', (state / 'compose.env').read_text())
                self.assertNotIn('RTC_LAN_IP=', (state / 'compose.env').read_text())
                self.assertIn(str(local.HERE / 'compose.signal.yaml'), local.compose_command())
                self.assertNotIn(str(local.HERE / 'compose.lan.yaml'), local.compose_command())
                local.initialize('127.0.0.1')
                self.assertNotIn(str(local.HERE / 'compose.signal.yaml'), local.compose_command())

    def test_invalid_signal_binding_is_rejected_before_files_change(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            with patch.object(local, 'STATE', state):
                for address in ['8.8.8.8', '0.0.0.0', '127.0.0.1', '::1']:
                    with self.assertRaises(ValueError):
                        local.initialize('127.0.0.1', address)
                self.assertEqual([], list(state.iterdir()))

    def test_up_applies_mounted_config_without_pulling_images(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / 'compose.env').write_text('RTC_LAN_IP=192.168.1.114\n')
            with patch.object(local, 'STATE', state), patch.object(local.subprocess, 'run') as run, patch('sys.argv', ['local.py', 'up', 'livekit']):
                local.main()
                command = run.call_args.args[0]
                self.assertIn(str(local.HERE / 'compose.lan.yaml'), command)
                self.assertEqual(['up', '-d', '--pull', 'never', '--force-recreate', 'livekit'], command[-6:])
                self.assertTrue(run.call_args.kwargs['check'])

    def test_lan_keeps_internal_ports_credentials_and_model_cache(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / 'tls').mkdir()
            (state / 'tls' / 'local.crt').write_text('existing-certificate')
            (state / 'tls' / 'local.key').write_text('existing-key')
            with patch.object(local, 'STATE', state), patch.object(local.subprocess, 'run') as run, contextlib.redirect_stdout(io.StringIO()):
                local.initialize('127.0.0.1')
                credentials = (state / 'credentials.json').read_text()
                cache = state / 'models' / 'existing-model'
                cache.write_text('cached')
                local.initialize('192.168.1.114')
                self.assertEqual(credentials, (state / 'credentials.json').read_text())
                self.assertEqual('cached', cache.read_text())
                config = (state / 'livekit.yaml').read_text()
                self.assertIn('node_ip: "192.168.1.114"', config)
                self.assertIn('enable_loopback_candidate: false', config)
                env = (state / 'compose.env').read_text()
                self.assertIn('RTC_BIND_IP=127.0.0.1\n', env)
                self.assertIn('RTC_LAN_IP=192.168.1.114\n', env)
                self.assertIn(str(local.HERE / 'compose.lan.yaml'), local.compose_command())
                self.assertEqual(0o600, (state / 'compose.env').stat().st_mode & 0o777)
                self.assertTrue(json.loads(credentials)['apiKey'])
                local.initialize('127.0.0.1')
                self.assertIn('enable_loopback_candidate: true', (state / 'livekit.yaml').read_text())
                self.assertNotIn(str(local.HERE / 'compose.lan.yaml'), local.compose_command())
                self.assertNotIn('RTC_LAN_IP=', (state / 'compose.env').read_text())
                self.assertEqual('existing-certificate', (state / 'tls' / 'local.crt').read_text())
                run.assert_not_called()

    def test_non_lan_addresses_are_rejected_before_any_files_change(self):
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(local, 'STATE', Path(directory)):
                for address in ['8.8.8.8', '::1', 'invalid']:
                    with self.assertRaises(ValueError):
                        local.initialize(address)
                self.assertEqual([], list(Path(directory).iterdir()))


if __name__ == '__main__':
    unittest.main()
