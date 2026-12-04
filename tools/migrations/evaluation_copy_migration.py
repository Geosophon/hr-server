"""Add evaluation copies and authenticated hidden entry; do not assign employee roles."""
import argparse
import datetime
import json
import time

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

MENU = 'evaluationCopyView'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    # Separate connections intentionally: compatible business DDL can safely precede metadata.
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
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-evaluation-copy'))")
                cur.execute((ROOT / 'src/main/resources/db/evaluation_copy_schema.sql').read_text())
            cur.execute("select to_regclass('hr_evaluation_copy') is not null")
            table_ready = cur.fetchone()[0]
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
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-evaluation-copy-metadata'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(
                    sql.Identifier(table), sql.SQL(' and ').join(
                        sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)),
                    [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate evaluation copy metadata: ' + table)
                if found:
                    if any(found[0].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Existing evaluation copy metadata differs: ' + table)
                    return
                changes.append({'table': table, 'before': None,
                                'after': {'id': base + len(changes) + 1, **row}})

            ensure('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': MENU,
                   'menu_name': '评价抄送查看', 'menu_icon': 'DocumentCopy',
                   'parent_menu_id': 'myInterview', 'menu_tree': 'myInterview/' + MENU,
                   'menu_seq': 90, 'router_name': 'hr_' + MENU,
                   'router_path': '/evaluation-copies/:copyId',
                   'component': 'recruitment/EvaluationCopyDetail', 'busi_mode': 0,
                   'is_hidden': 1}, ['application_id', 'client', 'menu_id'])
            for seq, (button, label) in enumerate((('detail', '查看抄送评价'), ('download', '查看抄送简历'))):
                ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': MENU,
                       'button_id': button, 'label': label, 'event': button, 'type': 'primary',
                       'seq': 10 + seq, 'display_position': 0, 'open_type': 0,
                       'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
                ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr',
                       'client': 'qw', 'menu_id': MENU, 'button_id': button},
                       ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/evaluation-copy-metadata-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'changes': changes}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(
                        sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'copyTableReady': table_ready,
                      'metadataChanges': len(changes), 'employeeRolesChanged': False,
                      'rolePermissionsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
