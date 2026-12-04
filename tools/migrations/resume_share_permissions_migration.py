"""Grant resume sharing to active roles with an existing visible source menu; check by default."""
import argparse
import datetime
import hashlib
import json
import time

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

MENUS = ('applicationList', 'resumePool', 'interviewTaskList')
KEYS = ('tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id')


def digest(rows):
    return hashlib.sha256(json.dumps(sorted(json.dumps(dict(row), sort_keys=True, default=str)
                                           for row in rows)).encode()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes, backup = [], None
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('set transaction isolation level repeatable read' + ('' if args.apply else ' read only'))
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-resume-share-permissions'))")
            for menu in MENUS:
                cur.execute("select b.no_auth from zz_menu_button b join zz_tenant_menu_button t on "
                            "t.application_id=b.application_id and t.menu_id=b.menu_id and t.button_id=b.button_id "
                            "where b.application_id='hr' and b.menu_id=%s and b.button_id='shareResume' "
                            "and t.tenant_id='zz' and t.client='qw'", [menu])
                if [dict(row) for row in cur.fetchall()] != [{'no_auth': 0}]:
                    raise RuntimeError('Expected authenticated, tenant-available sharing button: ' + menu)
            # Match the framework ordinary-role menu availability joins; do not infer other menu grants.
            cur.execute("select distinct p.role_id,p.menu_id from zz_permission p "
                        "join zz_tenant_role r on (r.tenant_id,r.application_id,r.role_id)="
                        "(p.tenant_id,p.application_id,p.role_id) and r.status=1 "
                        "join zz_tenant_menu_button t on (t.tenant_id,t.application_id,t.menu_id,t.button_id)="
                        "(p.tenant_id,p.application_id,p.menu_id,p.button_id) and t.client='qw' "
                        "join zz_menu m on (m.application_id,m.menu_id)=(p.application_id,p.menu_id) and m.client='qw' "
                        "where p.tenant_id='zz' and p.application_id='hr' and p.menu_id=any(%s) "
                        "and p.button_id<>'shareResume' order by p.menu_id,p.role_id", [list(MENUS)])
            targets = [dict(row) for row in cur.fetchall()]
            before = {}
            for table in ('zz_permission', 'zz_user_role', 'zz_tenant_role'):
                cur.execute(sql.SQL('select * from {}').format(sql.Identifier(table)))
                before[table] = [dict(row) for row in cur.fetchall()]
            base = int(time.time() * 1000) * 1000000
            for target in targets:
                row = {'tenant_id': 'zz', 'application_id': 'hr', **target, 'button_id': 'shareResume'}
                cur.execute('select id from zz_permission where ' + ' and '.join(key + '=%s' for key in KEYS),
                            [row[key] for key in KEYS])
                existing = cur.fetchall()
                if len(existing) > 1:
                    raise RuntimeError('Duplicate sharing permission')
                if not existing:
                    changes.append({'table': 'zz_permission', 'before': None,
                                    'after': {'id': base + len(changes) + 1, **row}})
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/resume-share-permissions-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'scope': ['zz', 'hr', 'qw'], 'targets': targets, 'changes': changes,
                               'beforeHashes': {table: digest(rows) for table, rows in before.items()}},
                              stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into zz_permission ({}) values ({})').format(
                        sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
                inserted = {change['after']['id'] for change in changes}
                for table, original in before.items():
                    cur.execute(sql.SQL('select * from {}').format(sql.Identifier(table)))
                    current = [dict(row) for row in cur.fetchall()]
                    retained = [row for row in current if table != 'zz_permission' or row['id'] not in inserted]
                    if digest(original) != digest(retained):
                        raise RuntimeError('Unexpected existing permission/role changes: ' + table)
                cur.execute("select role_id,menu_id from zz_permission where tenant_id='zz' "
                            "and application_id='hr' and button_id='shareResume' and menu_id=any(%s)", [list(MENUS)])
                granted = {(row['role_id'], row['menu_id']) for row in cur.fetchall()}
                if not all((row['role_id'], row['menu_id']) in granted for row in targets):
                    raise RuntimeError('Incomplete sharing grants')
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'permissionChanges': len(changes),
                      'targets': targets, 'backup': str(backup) if backup else None,
                      'existingPermissionsAndRolesUnchanged': True, 'businessRowsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
