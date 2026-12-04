"""Complete internal scheduling actions for roles already allowed to create interviews."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

KEYS = ('tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id')
ACTIONS = {'applications': 'applications', 'digitalOffer': 'digitalOffer'}


def dependent_permission(source, button):
    if (source.get('tenant_id') != 'zz' or source.get('application_id') != 'hr'
            or source.get('menu_id') != 'appointmentList' or source.get('button_id') != 'plan'
            or not source.get('role_id') or button not in ACTIONS):
        raise ValueError('Only existing interview creation permissions may be inherited')
    return {**{key: value for key, value in source.items() if key != 'id'}, 'button_id': button}


def inherit_creation_permissions(cur, ensure):
    for button, dataset in ACTIONS.items():
        cur.execute("select no_auth from zz_menu_button where application_id='hr' and menu_id='appointmentList' and button_id=%s", (button,))
        rows = cur.fetchall()
        if len(rows) != 1 or rows[0]['no_auth'] != 0:
            raise RuntimeError('Expected an authenticated scheduling action: ' + button)
        cur.execute("select dataset_id from zz_menu_button_op where application_id='hr' and menu_id='appointmentList' and button_id=%s and d_application_id='hr' and model_id='schedule'", (button,))
        if [row['dataset_id'] for row in cur.fetchall()] != [dataset]:
            raise RuntimeError('Unexpected scheduling action mapping: ' + button)
    cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' and menu_id='appointmentList' and button_id='plan'")
    for source in cur.fetchall():
        for button in ACTIONS:
            ensure('zz_permission', dependent_permission(dict(source), button), KEYS)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-schedule-creation-permissions'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select id from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate permission metadata')
                if found:
                    return
                after = {'id': base + len(changes) + 1, **row}
                if args.apply:
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, after)), sql.SQL(',').join(sql.Placeholder() for _ in after)), list(after.values()))
                changes.append({'table': table, 'after': after})

            inherit_creation_permissions(cur, ensure)
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/schedule-creation-permissions-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'changes': changes}, stream, ensure_ascii=False, default=str, indent=2)
                    stream.write('\n')
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'permissionChanges': len(changes), 'roles': sorted({change['after']['role_id'] for change in changes}), 'employeeRolesChanged': False, 'businessRowsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
