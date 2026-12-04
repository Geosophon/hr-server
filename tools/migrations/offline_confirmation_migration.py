"""Add interview confirmation facts and the HR action; never assign employee roles."""
import argparse
import json
import time
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/offline-confirmation-metadata.json'


def norm(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback-metadata', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select exists(select 1 from information_schema.columns where table_schema='hr' and table_name='hr_schedule_proposal' and column_name='confirmation_details')")
            column_before = cur.fetchone()[0]
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-offline-confirmation-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/offline_confirmation_schema.sql').read_text())
            if args.rollback_metadata and column_before:
                cur.execute("select count(*) from hr_schedule_proposal where state='awaiting_interviewer' and candidate_confirmed_at is not null")
                assert cur.fetchone()[0] == 0, 'Candidate-first confirmations exist; keep the compatible runtime and use forward repair'
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            if args.apply or args.rollback_metadata:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-offline-confirmation-metadata'))")

            def read(table, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), list(keys.values()))
                rows = cur.fetchall()
                assert len(rows) < 2, 'Duplicate metadata'
                return dict(rows[0]) if rows else None

            def values(row):
                return [Json(v) if isinstance(v, (dict, list)) else v for v in row.values()]

            def upsert(table, row, keys):
                before = read(table, {k: row[k] for k in keys})
                if before and all(norm(before.get(k)) == norm(v) for k, v in row.items()):
                    return
                if not args.apply:
                    changes.append({'table': table})
                    return
                if before:
                    cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), values(row) + [before['id']])
                else:
                    row = {'id': base + len(changes) + 1, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), values(row))
                changes.append({'table': table, 'before': norm(before), 'after': norm(read(table, {'id': before['id'] if before else row['id']}))})

            if args.rollback_metadata:
                saved = json.loads(BACKUP.read_text())['changes']
                for entry in saved:
                    assert norm(read(entry['table'], {'id': entry['after']['id']})) == entry['after'], 'Metadata changed; review rollback conflict'
                for entry in reversed(saved):
                    if entry['before']:
                        row = {k: v for k, v in entry['before'].items() if k != 'id'}
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), values(row) + [entry['after']['id']])
                    else:
                        cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])), [entry['after']['id']])
                print(json.dumps({'mode': 'rollback-metadata', 'restoredRows': len(saved), 'businessFacts': 'preserved; additive column retained'}))
                return

            button = 'registerConfirmation'
            label = '登记线下确认'
            upsert('zz_dataset', {'application_id': 'hr', 'model_id': 'schedule', 'dataset_id': button, 'dataset_type': 'bean', 'dataset_desc': label}, ['application_id', 'model_id', 'dataset_id'])
            if not read('zz_button', {'application_id': 'hr', 'button_id': button}):
                template = read('zz_button', {'application_id': 'hr', 'button_id': 'preview'})
                assert template
                row = {k: v for k, v in template.items() if k != 'id'}
                row.update(button_id=button, button_name=label, button_label=label, button_event=button, button_icon='Select')
                upsert('zz_button', row, ['application_id', 'button_id'])
            template = read('zz_menu_button', {'application_id': 'hr', 'menu_id': 'appointmentList', 'button_id': 'detail'})
            assert template
            row = {k: v for k, v in template.items() if k != 'id'}
            row.update(button_id=button, label=label, event=button, icon='Select', seq=25, display_position=2, no_auth=0)
            upsert('zz_menu_button', row, ['application_id', 'menu_id', 'button_id'])
            upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'appointmentList', 'button_id': button, 'model_id': 'schedule', 'dataset_id': button}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
            upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': 'appointmentList', 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            assert read('zz_role', {'application_id': 'hr', 'role_id': 'hr_recruiter'})
            upsert('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': 'hr_recruiter', 'menu_id': 'appointmentList', 'button_id': button}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                saved = json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else []
                merged = {(r['table'], r['after']['id']): r for r in saved}
                for entry in changes:
                    key = (entry['table'], entry['after']['id'])
                    if key in merged:
                        merged[key]['after'] = entry['after']
                    else:
                        merged[key] = entry
                BACKUP.parent.mkdir(exist_ok=True)
                temporary = BACKUP.with_suffix('.tmp')
                temporary.write_text(json.dumps({'scope': 'hr/zz interview offline confirmation', 'columnExistedBeforeApply': column_before, 'changes': list(merged.values())}, ensure_ascii=False, indent=2) + '\n')
                temporary.chmod(0o600)
                temporary.replace(BACKUP)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'columnPresent': column_before or args.apply, 'metadataChanges': len(changes), 'personnelGrantsChanged': False}))


if __name__ == '__main__':
    main()
