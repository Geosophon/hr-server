"""Prepare resume snapshot storage and sharing buttons; never assign employee roles."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

MENU = 'resumeShareView'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    required = {'id', 'tenant_id', 'application_id', 'application_record_id', 'source_kind',
                'source_id', 'snapshot_html', 'snapshot_hash', 'mask_version', 'token_hash',
                'token_cipher', 'key_id', 'request_key', 'request_hash', 'expires_at', 'revoked_at',
                'founder', 'founder_name', 'found_time', 'updater', 'updater_name', 'update_time', 'actor_type'}
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-resume-share'))")
                cur.execute((ROOT / 'src/main/resources/db/resume_share_schema.sql').read_text())
            cur.execute("select to_regclass('hr_resume_share') is not null")
            ready = cur.fetchone()[0]
            cur.execute("select column_name from information_schema.columns where table_schema=current_user and table_name='hr_resume_share'")
            missing = sorted(required - {row[0] for row in cur.fetchall()})
            if ready and missing:
                raise RuntimeError('Existing resume share schema is incompatible: ' + ','.join(missing))
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-resume-share-metadata'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),
                    sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)),
                    [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate resume share metadata: ' + table)
                if found:
                    if any(found[0].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Existing resume share metadata differs: ' + table)
                    return
                changes.append({'table': table, 'before': None, 'after': {'id': base + len(changes) + 1, **row}})

            ensure('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': MENU,
                'menu_name': '我的简历分享', 'menu_icon': 'Share', 'parent_menu_id': 'myInterview',
                'menu_tree': 'myInterview/' + MENU, 'menu_seq': 91, 'router_name': 'hr_' + MENU,
                'router_path': '', 'component': '', 'busi_mode': 0, 'is_hidden': 1}, ['application_id', 'client', 'menu_id'])
            for menu, buttons in [(name, [('shareResume', '分享简历')]) for name in ('applicationList', 'resumePool', 'interviewTaskList')] + [(MENU, [('mine', '我的分享记录'), ('revoke', '撤销本人分享')])]:
                for seq, (button, label) in enumerate(buttons):
                    ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button,
                        'label': label, 'event': button, 'type': 'primary', 'seq': 80 + seq,
                        'display_position': 0, 'open_type': 0, 'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
                    ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
                        'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/resume-share-metadata-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'changes': changes}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']),
                        sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'shareTableReady': ready,
        'missingColumns': missing, 'metadataChanges': len(changes), 'rolePermissionsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
