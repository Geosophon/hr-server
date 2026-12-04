"""Add recoverable settings deletion and register its guarded buttons; never change existing role grants."""
import argparse
import json
import time
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/settings-delete-metadata.json'
FEATURES = [('companyProfile', 'company', '公司介绍'), ('jobCategoryList', 'jobCategory', '职位分类')]
TABLES = ['hr_company_profile', 'hr_job_category']


def norm(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("set local lock_timeout='10s'")
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-settings-delete-schema',))
            def counts():
                result = {}
                for table in TABLES:
                    cur.execute(sql.SQL('select count(*) from {}').format(sql.Identifier(table)))
                    result[table] = cur.fetchone()[0]
                return result
            before = counts()
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/settings_delete_schema.sql').read_text())
            cur.execute("select table_name from information_schema.columns where table_schema=current_user and table_name=any(%s) and column_name='archived'", (TABLES,))
            columns = sorted(row[0] for row in cur.fetchall())
            if args.apply:
                assert columns == sorted(TABLES)
            assert counts() == before, 'Business rows changed during migration'

    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-settings-delete-metadata',))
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
                for entry in reversed(saved):
                    if entry['before']:
                        row = {key: value for key, value in entry['before'].items() if key != 'id'}
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in row)), values(row) + [entry['before']['id']])
                    else:
                        cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])), [entry['after']['id']])
                print(json.dumps({'mode': 'rollback', 'restoredRows': len(saved), 'businessRowsUnchanged': True, 'compatibleColumnsRetained': columns}))
                return
            for menu, model, label in FEATURES:
                assert read('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': menu}), 'Existing menu missing'
                upsert('zz_dataset', {'application_id': 'hr', 'model_id': model, 'dataset_id': 'delete', 'dataset_type': 'bean', 'dataset_desc': label + '归档删除'}, ['application_id', 'model_id', 'dataset_id'])
                if not read('zz_button', {'application_id': 'hr', 'button_id': 'delete'}):
                    upsert('zz_button', {'application_id': 'hr', 'button_id': 'delete', 'button_name': '删除', 'button_label': '删除', 'button_event': 'delete', 'button_icon': 'Delete', 'button_type': 'primary', 'button_idx': 9}, ['application_id', 'button_id'])
                upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': 'delete', 'label': '删除', 'event': 'delete', 'icon': 'Delete', 'type': 'primary', 'seq': 590, 'display_position': 2, 'open_type': 0, 'op': 0, 'no_auth': 0, 'link': 1, 'text': 1}, ['application_id', 'menu_id', 'button_id'])
                upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': menu, 'button_id': 'delete', 'model_id': model, 'dataset_id': 'delete'}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': menu, 'button_id': 'delete'}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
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
                BACKUP.write_text(json.dumps({'changes': list(merged.values())}, ensure_ascii=False, indent=2) + '\n')
                BACKUP.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'archivedColumns': columns, 'businessRowsUnchanged': True, 'metadataChanges': len(changes), 'existingRoleGrantsUnchanged': True}, ensure_ascii=False))


if __name__ == '__main__':
    main()
