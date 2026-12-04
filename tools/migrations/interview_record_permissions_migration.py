"""Inherit interview record access from existing detail permissions; preserve employee/job scopes."""
import argparse
import datetime
import json
import time

from psycopg2 import sql
from psycopg2.extras import RealDictCursor

from tools.migrations.init_platform import ROOT, CONFIG, connect

DETAIL_ROLES = {
    'applicationList': ('hr_recruiter', 'hr_approver'),
    'appointmentList': ('hr_recruiter',),
}
PERMISSION_KEYS = ('tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id')


def record_permission(permission):
    if (permission.get('tenant_id') != 'zz' or permission.get('application_id') != 'hr'
            or permission.get('button_id') != 'detail'
            or permission.get('role_id') not in DETAIL_ROLES.get(permission.get('menu_id'), ())):
        raise ValueError('Only existing HR detail permissions accepted by RecruitmentAccess can be inherited')
    return {**{key: value for key, value in permission.items() if key != 'id'}, 'button_id': 'recordDetail'}


def inherit_record_permissions(cur, ensure):
    for menu, roles in DETAIL_ROLES.items():
        cur.execute("select no_auth from zz_menu_button where application_id='hr' and menu_id=%s and button_id='recordDetail'", (menu,))
        buttons = cur.fetchall()
        assert len(buttons) == 1 and buttons[0]['no_auth'] == 0, 'Authenticated recordDetail button must exist'
        cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' and menu_id=%s and button_id='detail' and role_id=any(%s)", (menu, list(roles)))
        for permission in cur.fetchall():
            ensure('zz_permission', record_permission(dict(permission)), PERMISSION_KEYS)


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
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-record-permissions'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select id from {} where {}').format(
                    sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)),
                    [row[key] for key in keys])
                found = cur.fetchall()
                assert len(found) <= 1, 'Duplicate permission metadata'
                if found:
                    return
                after = {'id': base + len(changes) + 1, **row}
                if args.apply:
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(
                        sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, after)),
                        sql.SQL(',').join(sql.Placeholder() for _ in after)), list(after.values()))
                changes.append({'table': table, 'after': after})

            inherit_record_permissions(cur, ensure)
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/interview-record-permissions-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                backup.write_text(json.dumps({'changes': changes}, ensure_ascii=False, default=str, indent=2) + '\n')
                backup.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'rolePermissionChanges': len(changes),
                      'employeeRolesChanged': False, 'jobScopesChanged': False, 'businessRowsChanged': False}))


if __name__ == '__main__':
    main()
