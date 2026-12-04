"""Register the appointment reminder button and inherit existing meeting-action grants."""
import argparse
from contextlib import closing
import json
import time
from pathlib import Path

APP = 'hr'
CLIENT = 'qw'
TENANT = 'zz'
MENU = 'appointmentList'
BUTTON = 'remind'
SCOPE = 'hr-appointment-reminder-v1'


def metadata(cursor):
    yield 'zz_button', dict(application_id=APP, button_id=BUTTON, button_name='催办',
                            button_label='催办', button_event=BUTTON, button_icon='Bell', button_type='primary', button_idx=25), ('application_id', 'button_id')
    yield 'zz_menu_button', dict(application_id=APP, menu_id=MENU, button_id=BUTTON, label='催办',
                                 event=BUTTON, icon='Bell', type='primary', seq=25, display_position=2, open_type=0,
                                 op=0, no_auth=0, link=1, text=1), ('application_id', 'menu_id', 'button_id')
    yield 'zz_tenant_menu_button', dict(tenant_id=TENANT, application_id=APP, client=CLIENT, menu_id=MENU, button_id=BUTTON), (
        'tenant_id', 'application_id', 'client', 'menu_id', 'button_id')
    cursor.execute("""
        select distinct p.role_id from zz_permission p
        join zz_tenant_role r on r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.role_id=p.role_id and r.status=1
        where p.tenant_id=%s and p.application_id=%s and p.menu_id=%s and p.button_id='meeting'
          and exists(select 1 from zz_permission d where d.tenant_id=p.tenant_id and d.application_id=p.application_id
                     and d.menu_id=p.menu_id and d.role_id=p.role_id and d.button_id='detail')
        order by p.role_id
    """, (TENANT, APP, MENU))
    for role in cursor.fetchall():
        yield 'zz_permission', dict(tenant_id=TENANT, application_id=APP, menu_id=MENU, button_id=BUTTON, role_id=role['role_id']), (
            'tenant_id', 'application_id', 'menu_id', 'button_id', 'role_id')


def changes_for(cursor, sql):
    changes = []
    cursor.execute('select id from zz_menu where application_id=%s and client=%s and menu_id=%s', (APP, CLIENT, MENU))
    if len(cursor.fetchall()) != 1:
        raise RuntimeError('Expected one appointment menu')
    for table, row, keys in list(metadata(cursor)):
        where = sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)
        cursor.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), where), [row[key] for key in keys])
        found = cursor.fetchall()
        if len(found) > 1 or found and any(found[0].get(key) != value for key, value in row.items()):
            raise RuntimeError(f'Existing registration differs for {table}')
        if not found:
            changes.append({'table': table, 'row': {'id': time.time_ns() + len(changes), **row}})
    return changes


def rollback(cursor, sql, path):
    backup = json.loads(path.read_text(encoding='utf-8'))
    if backup.get('scope') != SCOPE:
        raise RuntimeError('Unexpected reminder migration snapshot')
    for change in reversed(backup['changes']):
        table, row = change['table'], change['row']
        if table not in {'zz_button', 'zz_menu_button', 'zz_tenant_menu_button', 'zz_permission'}:
            raise RuntimeError('Unexpected snapshot table')
        if row.get('application_id') != APP or row.get('button_id') != BUTTON or not isinstance(row.get('id'), int):
            raise RuntimeError('Unexpected snapshot row')
        if table != 'zz_button' and row.get('menu_id') != MENU or table in {'zz_tenant_menu_button', 'zz_permission'} and row.get('tenant_id') != TENANT:
            raise RuntimeError('Unexpected reminder menu or tenant')
        cursor.execute(sql.SQL('select * from {} where id=%s for update').format(sql.Identifier(table)), (row['id'],))
        existing = cursor.fetchone()
        if existing is None:
            continue
        if any(existing.get(key) != value for key, value in row.items()):
            raise RuntimeError('Reminder metadata changed since migration')
        if table == 'zz_button':
            cursor.execute('select id from zz_menu_button where application_id=%s and button_id=%s limit 1', (APP, BUTTON))
            if cursor.fetchone():
                continue
        cursor.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(table)), (row['id'],))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply', action='store_true')
    mode.add_argument('--rollback', type=Path)
    args = parser.parse_args()
    from psycopg2 import sql
    from psycopg2.extras import RealDictCursor
    from tools.migrations.init_platform import ROOT, CONFIG, connect

    with closing(connect(CONFIG['anyline']['datasource'])) as db, db, db.cursor(cursor_factory=RealDictCursor) as cursor:
        if not (args.apply or args.rollback):
            cursor.execute('set transaction read only')
        cursor.execute('select current_user as username, current_schema() as schema')
        if dict(cursor.fetchone()) != {'username': CONFIG["anyline"]["datasource"]["username"], 'schema': CONFIG["anyline"]["datasource"]["username"]}:
            raise RuntimeError('Unexpected platform database identity')
        cursor.execute("set local lock_timeout='5s'")
        cursor.execute("set local statement_timeout='30s'")
        if args.apply or args.rollback:
            cursor.execute('select pg_advisory_xact_lock(hashtext(%s))', (SCOPE,))
        if args.rollback:
            rollback(cursor, sql, args.rollback)
            print(json.dumps({'mode': 'rollback'}))
            return
        changes = changes_for(cursor, sql)
        snapshot = None
        if args.apply and changes:
            snapshot = ROOT / '.local' / f'appointment-reminder-{time.time_ns()}.json'
            snapshot.parent.mkdir(exist_ok=True)
            with snapshot.open('x', encoding='utf-8') as stream:
                snapshot.chmod(0o600)
                json.dump({'scope': SCOPE, 'changes': changes}, stream, ensure_ascii=False, indent=2)
            for change in changes:
                row = change['row']
                cursor.execute(sql.SQL('insert into {} ({}) values ({})').format(
                    sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, row)),
                    sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
        print(json.dumps({'mode': 'apply' if args.apply else 'preview', 'changes': changes,
                          'snapshot': str(snapshot) if snapshot else None}, ensure_ascii=False))


if __name__ == '__main__':
    main()
