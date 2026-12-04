"""Encrypt legacy local model credentials into the shared HR database, preserving all reference IDs."""
import argparse
import base64
import datetime
import hmac
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time

from tools.migrations.init_platform import ROOT, CONFIG, connect

FORMAT = 'aes-256-gcm-v1'
SCOPE = ('zz', 'hr')
REFERENCE = re.compile(r'[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}')


def flatten(value, prefix=''):
    result = {}
    for key, item in value.items():
        name = prefix + str(key)
        if isinstance(item, dict):
            result.update(flatten(item, name + '.'))
        else:
            result[name] = item
    return result


def resolved(value):
    value = str(value or '')
    match = re.fullmatch(r'\$\{([A-Za-z_][A-Za-z0-9_]*):(.*)\}', value)
    return os.environ.get(match[1], match[2]) if match else value


def encryption_config():
    props = flatten(CONFIG)
    key = resolved(props.get('zz.platform.sd.auth.ext-login.credential-key')).strip()
    key_id = resolved(props.get('zz.platform.sd.auth.ext-login.credential-key-id')) or 'env-v1'
    try:
        valid = len(base64.b64decode(key, validate=True)) == 32
    except ValueError:
        valid = False
    if not valid or not key:
        raise ValueError('Configure zz.platform.sd.auth.ext-login.credential-key as a Base64 32-byte master key before migration')
    if not 1 <= len(key_id) <= 120:
        raise ValueError('Invalid encryption key ID')
    return key, key_id


def crypto(mode, key, values):
    """Master key and plaintext travel only over stdin, never process arguments, files or logs."""
    if not values:
        return []
    java = shutil.which('java')
    if not java:
        raise ValueError('JDK 21 is required for the existing platform AES-GCM migration format')
    data = '\n'.join([key] + [base64.b64encode(value).decode() for value in values]) + '\n'
    env = dict(os.environ)
    for option in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS'):
        env.pop(option, None)
    result = subprocess.run([java, str(ROOT / 'tools/common/LlmCredentialCrypto.java'), mode], input=data, text=True, capture_output=True, env=env, timeout=45, check=False)
    if result.returncode:
        raise ValueError('Credential encryption/decryption failed; check the shared master key. No credential values were printed')
    lines = result.stdout.splitlines()
    if len(lines) != len(values):
        raise ValueError('Unexpected credential cryptography response')
    return [base64.b64decode(line, validate=True) for line in lines]


def payload(reference, secret):
    return json.dumps({'tenantId': SCOPE[0], 'applicationId': SCOPE[1], 'reference': reference, 'secret': secret}, ensure_ascii=False, separators=(',', ':')).encode()


def read_legacy(path):
    if not path.exists():
        return {}
    if path.is_symlink() or path.stat().st_size > 2 * 1024 * 1024:
        raise ValueError('Legacy credential file must be a regular bounded file')
    data = json.loads(path.read_text())
    if not isinstance(data, dict) or len(data) > 1000:
        raise ValueError('Invalid legacy credential file')
    for ref, secret in data.items():
        if not REFERENCE.fullmatch(ref) or not isinstance(secret, str) or not secret.strip() or len(secret) > 4096 or any(ord(c) < 32 for c in secret):
            raise ValueError('Invalid legacy credential entry; no values were printed')
    return {ref: value.strip() for ref, value in data.items()}


def migrate(apply=False, credentials_file=None):
    legacy = read_legacy(Path(credentials_file) if credentials_file else ROOT / '.local/ai-secrets/entries.json')
    key, key_id = encryption_config()
    now = datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise ValueError('Unexpected business database scope')
            cur.execute("set local lock_timeout='10s'")
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-llm-credentials'))")
            cur.execute("select id,revision,credential_ref from hr_llm_model where tenant_id=%s and application_id=%s order by id", SCOPE)
            before = cur.fetchall()
            cur.execute("select credential_ref from hr_llm_model where tenant_id=%s and application_id=%s and status='enabled' and authentication='bearer'", SCOPE)
            active = {row[0] for row in cur.fetchall() if row[0]}
            cur.execute("select to_regclass('hr_llm_credential') is not null")
            present = cur.fetchone()[0]
            existing = {}
            if present:
                cur.execute('select reference,cipher_text,key_id,encryption_format from hr_llm_credential where tenant_id=%s and application_id=%s', SCOPE)
                existing = {r[0]: r[1:] for r in cur.fetchall()}
            required = sorted(set(legacy) | active)
            unreadable = active - set(existing) - set(legacy)
            if unreadable:
                raise ValueError(f'{len(unreadable)} active credentials are absent from both the database and this legacy file; run migration where the original file exists')
            check_refs = [ref for ref in required if ref in existing]
            for ref in check_refs:
                if existing[ref][1:] != (key_id, FORMAT):
                    raise ValueError('Stored credential key ID or format differs; do not overwrite or rotate the master key during migration')
            decoded = crypto('decrypt', key, [base64.b64decode(existing[ref][0], validate=True) for ref in check_refs])
            for ref, raw in zip(check_refs, decoded):
                value = json.loads(raw)
                if set(value) != {'tenantId', 'applicationId', 'reference', 'secret'} or (value['tenantId'], value['applicationId'], value['reference']) != (*SCOPE, ref):
                    raise ValueError('Encrypted credential context mismatch')
                if ref in legacy and not hmac.compare_digest(value['secret'].encode(), legacy[ref].encode()):
                    raise ValueError('Legacy reference conflicts with an existing database credential; existing data was preserved')
            additions = [ref for ref in sorted(legacy) if ref not in existing]
            encrypted = crypto('encrypt', key, [payload(ref, legacy[ref]) for ref in additions])
            if crypto('decrypt', key, encrypted) != [payload(ref, legacy[ref]) for ref in additions]:
                raise ValueError('Encrypted credential round-trip verification failed')
            if apply:
                cur.execute((ROOT / 'src/main/resources/db/llm_credentials_schema.sql').read_text())
                base = int(time.time() * 1000) * 1000000
                for index, (ref, raw) in enumerate(zip(additions, encrypted)):
                    cur.execute("insert into hr_llm_credential (id,tenant_id,application_id,reference,cipher_text,key_id,encryption_format,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,%s,%s,%s,%s,%s,%s,0,'模型密钥加密迁移',%s,0,'模型密钥加密迁移',%s,'system')", (base + index, *SCOPE, ref, base64.b64encode(raw).decode(), key_id, FORMAT, now, now))
                cur.execute('select reference,cipher_text from hr_llm_credential where tenant_id=%s and application_id=%s and reference=any(%s)', (*SCOPE, required))
                saved = dict(cur.fetchall())
                actual = crypto('decrypt', key, [base64.b64decode(saved[ref]) for ref in required])
                for ref, raw in zip(required, actual):
                    value = json.loads(raw)
                    if (value['tenantId'], value['applicationId'], value['reference']) != (*SCOPE, ref):
                        raise ValueError('Persisted credential verification failed')
                    if ref in legacy and not hmac.compare_digest(value['secret'].encode(), legacy[ref].encode()):
                        raise ValueError('Persisted credential value verification failed')
                if not active.issubset(saved):
                    raise ValueError('Active model credential migration is incomplete')
            cur.execute('select id,revision,credential_ref from hr_llm_model where tenant_id=%s and application_id=%s order by id', SCOPE)
            if cur.fetchall() != before:
                raise ValueError('Model references changed during migration; rolled back')
            return {'mode': 'apply' if apply else 'check', 'tablePresent': present or apply, 'legacyEntries': len(legacy), 'credentialsToImport': len(additions), 'activeReferences': len(active), 'modelReferencesUnchanged': True, 'legacyFileKept': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--credentials-file', type=Path)
    args = parser.parse_args()
    try:
        report = migrate(args.apply, args.credentials_file)
    except (ValueError, OSError, subprocess.TimeoutExpired) as error:
        raise SystemExit(str(error)) from None
    print(json.dumps(report, ensure_ascii=False))


if __name__ == '__main__':
    main()
