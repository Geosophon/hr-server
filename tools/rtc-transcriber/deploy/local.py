"""Local Docker infrastructure only. Never reads HR bootstrap or migrates business databases."""
import argparse
import ipaddress
import json
from pathlib import Path
import secrets
import subprocess

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
STATE = ROOT / '.local' / 'rtc-docker'


def private(path, value):
    path.write_text(value)
    path.chmod(0o600)


def initialize(address, signal_bind_ip=None):
    ip = ipaddress.ip_address(address)
    if ip.version != 4 or not (ip.is_private or ip.is_loopback):
        raise ValueError('Use an IPv4 loopback or private LAN address')
    signal_ip = ipaddress.ip_address(signal_bind_ip) if signal_bind_ip else None
    if signal_ip and (signal_ip.version != 4 or not signal_ip.is_private or signal_ip.is_loopback or signal_ip.is_unspecified):
        raise ValueError('Signal binding requires a private non-loopback IPv4 address')
    STATE.mkdir(parents=True, exist_ok=True)
    STATE.chmod(0o700)
    (STATE / 'models').mkdir(exist_ok=True)
    credentials = STATE / 'credentials.json'
    if not credentials.exists():
        private(credentials, json.dumps({'apiKey': 'hr-local-' + secrets.token_hex(6), 'apiSecret': secrets.token_hex(32)}, indent=2) + '\n')
    keys = json.loads(credentials.read_text())
    private(STATE / 'livekit.yaml', f'''port: 7880
bind_addresses: ["0.0.0.0"]
log_level: warn
rtc:
  tcp_port: 7881
  udp_port: 7882
  use_external_ip: false
  node_ip: {json.dumps(str(ip))}
  enable_loopback_candidate: {str(ip.is_loopback).lower()}
keys:
  {keys['apiKey']}: {keys['apiSecret']}
turn:
  enabled: true
  udp_port: 3478
  tls_port: 0
  relay_range_start: 30000
  relay_range_end: 30039
  allow_restricted_peer_cidrs: ["127.0.0.1/32", "172.16.0.0/12", "192.168.0.0/16"]
''')
    bind = '127.0.0.1'
    lan = '' if ip.is_loopback else f'RTC_LAN_IP={ip}\n'
    signal = f'RTC_SIGNAL_BIND_IP={signal_ip}\n' if signal_ip else ''
    private(STATE / 'compose.env', f'''RTC_STATE_DIR={STATE}
RTC_BIND_IP={bind}
{lan}{signal}RTC_LIVEKIT_IMAGE=livekit/livekit-server@sha256:28fd7d58cee32086c777235824e7a2057663d962156a039c34156016ea102af7
RTC_FUNASR_IMAGE=registry.cn-hangzhou.aliyuncs.com/funasr_repo/funasr@sha256:2d719554ea8168bfb6b5fe04c03353d8863f709653b2ac144408f9e2aff02948
RTC_NGINX_IMAGE=nginx@sha256:65645c7bb6a0661892a8b03b89d0743208a18dd2f3f17a54ef4b76fb8e2f2a10
''')
    tls = STATE / 'tls'
    tls.mkdir(exist_ok=True)
    certificate, key = tls / 'local.crt', tls / 'local.key'
    if not certificate.exists():
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '30',
            '-subj', '/CN=HR local RTC test', '-addext', f'subjectAltName=DNS:localhost,IP:127.0.0.1,IP:{ip}',
            '-keyout', str(key), '-out', str(certificate)], check=True, capture_output=True)
        key.chmod(0o600)
    private(STATE / 'nginx.conf', '''events {}
http {
  access_log off;
  error_log /dev/stderr warn;
  map $http_upgrade $connection_upgrade { default upgrade; '' close; }
  server {
    listen 8443 ssl;
    ssl_certificate /etc/hr-tls/local.crt;
    ssl_certificate_key /etc/hr-tls/local.key;
    ssl_protocols TLSv1.2 TLSv1.3;
    location / {
      proxy_pass http://livekit:7880;
      proxy_http_version 1.1;
      proxy_set_header Upgrade $http_upgrade;
      proxy_set_header Connection $connection_upgrade;
      proxy_read_timeout 3600s;
    }
  }
}
''')
    print('Initialized local RTC infrastructure; secrets kept in', STATE)
    print('LiveKit ws://127.0.0.1:7880; local TLS wss://' + bind + ':17443; ASR ws://127.0.0.1:10096')
    if not ip.is_loopback:
        print(f'LAN LiveKit ws://{ip}:7880; ICE and TURN also bound to this LAN address.')
    if signal_ip:
        print(f'Additional signal-only endpoint ws://{signal_ip}:7880; media/TURN configuration unchanged.')
    print('Self-signed TLS is for local testing; no system/browser trust settings were changed.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['init', 'up', 'down', 'status'])
    parser.add_argument('services', nargs='*')
    parser.add_argument('--advertise-ip', default='127.0.0.1')
    parser.add_argument('--signal-bind-ip', help='Optional private LAN/VPN IPv4 for TCP signaling only')
    args = parser.parse_args()
    if set(args.services) - {'livekit', 'tls', 'funasr'}:
        parser.error('Unknown local service')
    if args.command == 'init':
        initialize(args.advertise_ip, args.signal_bind_ip)
        return
    if not (STATE / 'compose.env').exists():
        parser.error('Run init first')
    command = compose_command()
    if args.command == 'up':
        # Compose cannot detect changes inside the generated bind-mounted config.
        command += ['up', '-d', '--pull', 'never', '--force-recreate'] + args.services
    elif args.command == 'down':
        command += ['down']  # Keep images, credentials and model cache.
    else:
        command += ['ps']
    subprocess.run(command, check=True)


def compose_command():
    command = ['docker', 'compose', '--env-file', str(STATE / 'compose.env'), '-f', str(HERE / 'compose.local.yaml')]
    if any(line.startswith('RTC_LAN_IP=') and line.partition('=')[2].strip() for line in (STATE / 'compose.env').read_text().splitlines()):
        command += ['-f', str(HERE / 'compose.lan.yaml')]
    if any(line.startswith('RTC_SIGNAL_BIND_IP=') and line.partition('=')[2].strip() for line in (STATE / 'compose.env').read_text().splitlines()):
        command += ['-f', str(HERE / 'compose.signal.yaml')]
    return command


if __name__ == '__main__':
    main()
