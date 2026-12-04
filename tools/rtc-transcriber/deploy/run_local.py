"""Run one local RTC business process using private configuration; never print credentials."""
import argparse
import json
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
STATE = ROOT / '.local' / 'rtc-docker'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('process', choices=['backend', 'worker'])
    args = parser.parse_args()
    env = os.environ.copy()
    if args.process == 'worker':
        config = json.loads((STATE / 'worker-config.json').read_text())
        for key in ('HR_RTC_BACKEND_URL', 'HR_RTC_CALLBACK_KEY', 'HR_RTC_ASR_URL', 'HR_RTC_WORKER_SLOTS'):
            env[key] = str(config[key])
        python = ROOT / '.local' / 'rtc-venv' / 'bin' / 'python'
        if not python.is_file():
            parser.error('The local RTC virtual environment is missing; install requirements.lock first')
        command = [str(python), '-u', str(ROOT / 'tools' / 'rtc-transcriber' / 'worker.py')]
    else:
        config = json.loads((STATE / 'worker-config.json').read_text())
        credentials = json.loads((STATE / 'credentials.json').read_text())
        env.update({
            'HR_LIVEKIT_ENABLED': 'true',
            'HR_RTC_TRANSCRIPTION_ENABLED': 'true',
            'HR_LIVEKIT_URL': 'ws://127.0.0.1:7880',
            'HR_LIVEKIT_CLIENT_URL': config.get('HR_LIVEKIT_CLIENT_URL', ''),
            'HR_LIVEKIT_API_KEY': credentials['apiKey'],
            'HR_LIVEKIT_API_SECRET': credentials['apiSecret'],
            'HR_RTC_TRANSCRIPTION_CALLBACK_KEY': config['HR_RTC_CALLBACK_KEY'],
            **config['frontendEntries'],
        })
        # This explicitly scoped launcher polls RTC tasks only. The normal HR launcher is unchanged.
        env['HR_WORKER_RTC_ONLY'] = 'true'
        env['HR_MAIL_CAPTURE_ENABLED'] = 'false'
        env['HR_AGENT_QUEUE_ENABLED'] = 'false'
        env['HR_OFFER_DOCUMENTS_ENABLED'] = 'false'
        command = ['/bin/sh', str(ROOT / 'tools' / 'ops' / 'start.sh')]
    os.chdir(ROOT)
    os.execvpe(command[0], command, env)


if __name__ == '__main__':
    main()
