"""Register the static user manual as the last HR menu; inherit dashboard read permissions."""
import argparse
import json
import time
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/user-manual-metadata.json'


def norm(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-navigation',))
            def read(table, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), list(keys.values()))
                records = cur.fetchall()
                assert len(records) < 2, 'Duplicate metadata'
                return dict(records[0]) if records else None
            def values(row):
                return [Json(value) if isinstance(value, (dict, list)) else value for value in row.values()]
            def upsert(table, row, keys):
                original = read(table, {key: row[key] for key in keys})
                if original and all(norm(original.get(key)) == norm(value) for key, value in row.items()):
                    return
                if not args.apply:
                    changes.append({'table': table, 'operation': 'update' if original else 'insert'})
                    return
                if original:
                    cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in row)), values(row) + [original['id']])
                else:
                    row = {'id': base + len(changes) + 1, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), values(row))
                changes.append({'table': table, 'before': norm(original), 'after': norm(read(table, {'id': original['id'] if original else row['id']}))})
            if args.rollback:
                saved = json.loads(BACKUP.read_text())['changes']
                for entry in saved:
                    assert norm(read(entry['table'], {'id': entry['after']['id']})) == entry['after'], 'Metadata changed; review rollback conflict'
                saved_ids = {(entry['table'], str(entry['after']['id'])) for entry in saved}
                for table in ('zz_menu_button', 'zz_menu_button_op', 'zz_tenant_menu_button', 'zz_permission'):
                    cur.execute(sql.SQL("select id from {} where application_id='hr' and menu_id='userManual'").format(sql.Identifier(table)))
                    assert all((table, str(row['id'])) in saved_ids for row in cur.fetchall()), 'New menu references prevent rollback'
                cur.execute("select count(*) as n from zz_menu where application_id='hr' and client='qw' and parent_menu_id='userManual'")
                assert cur.fetchone()['n'] == 0, 'New child menus prevent rollback'
                for entry in reversed(saved):
                    if entry['before']:
                        row = {key: value for key, value in entry['before'].items() if key != 'id'}
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in row)), values(row) + [entry['before']['id']])
                    else:
                        cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])), [entry['after']['id']])
                print(json.dumps({'mode': 'rollback', 'restoredRows': len(saved), 'businessRowsUnchanged': True}))
                return
            assert read('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': 'dashboard'}), 'Dashboard missing'
            cur.execute("select coalesce(max(menu_seq),0) as n from zz_menu where application_id='hr' and client='qw' and coalesce(parent_menu_id,'')='' and menu_id<>'userManual'")
            last_sequence = int(cur.fetchone()['n']) + 10
            upsert('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': 'userManual',
                'menu_name': '使用手册', 'menu_icon': 'Reading', 'menu_tree': 'userManual', 'parent_menu_id': '',
                'router_name': 'hr_userManual', 'router_path': '/manual', 'component': 'manual/index',
                'busi_mode': 0, 'is_hidden': 0, 'menu_seq': last_sequence}, ['application_id', 'client', 'menu_id'])
            upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': 'userManual', 'button_id': 'search',
                'label': '阅读手册', 'event': 'search', 'icon': 'Reading', 'type': 'primary', 'seq': 10,
                'display_position': 0, 'open_type': 0, 'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
            upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
                'menu_id': 'userManual', 'button_id': 'search'}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            cur.execute("select distinct role_id from zz_permission where tenant_id='zz' and application_id='hr' and menu_id='dashboard' and button_id='search'")
            roles = [row['role_id'] for row in cur.fetchall()]
            for role in roles:
                upsert('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role,
                    'menu_id': 'userManual', 'button_id': 'search'}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                saved = json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else []
                merged = {(entry['table'], entry['after']['id']): entry for entry in saved}
                for entry in changes:
                    key = (entry['table'], entry['after']['id'])
                    if key in merged:
                        merged[key]['after'] = entry['after']
                    else:
                        merged[key] = entry
                BACKUP.parent.mkdir(exist_ok=True)
                temporary = BACKUP.with_suffix('.tmp')
                temporary.write_text(json.dumps({'changes': list(merged.values())}, ensure_ascii=False, indent=2) + '\n')
                temporary.chmod(0o600)
                temporary.replace(BACKUP)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'businessRowsUnchanged': True, 'metadataChanges': len(changes), 'existingRoleGrantsUnchanged': True}, ensure_ascii=False))


if __name__ == '__main__':
    main()
