"""Fixed Offer role workflow; no employees, user roles, scopes or Offer decisions are changed."""
import argparse
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/offer-approval-migration.json'
ROLES = {'hr_manager': 'HR负责人', 'hr_general_manager': '总经理'}
ACTIONS = {'submitApproval': '提交审批', 'returnApproval': '退回上一级', 'rejectApproval': '驳回发起人'}
READ = ['search', 'options', 'detail', 'preview', 'download']
APPROVE = ['approve', 'returnApproval', 'rejectApproval']


def norm(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-approval-schema'))")
            cur.execute("select count(*) from information_schema.tables where table_schema='hr' and table_name='hr_offer_approval_round'")
            exists = cur.fetchone()[0] == 1
            if args.rollback and exists:
                cur.execute('select count(*) from hr_offer_approval_round')
                assert cur.fetchone()[0] == 0, 'Approval history exists: use forward repair; never switch back to the single-approval package'
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/offer_approval_schema.sql').read_text())
            cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_offer' and column_name='approval_round_id'")
            linked = cur.fetchone()[0] == 1
            cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_offer_approval_round' and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time')")
            reserved = cur.fetchone()[0]
            cur.execute("select pg_get_constraintdef(oid) from pg_constraint where conrelid='hr_employee_scope'::regclass and conname='hr_employee_scope_role_id_check'")
            definition = cur.fetchone()
            scope_ready = bool(definition and 'hr_manager' in definition[0] and 'hr_general_manager' in definition[0])
            if args.apply:
                assert linked and reserved == 7 and scope_ready
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-approval-metadata'))")

            def read(table, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), list(keys.values()))
                rows = cur.fetchall()
                assert len(rows) < 2
                return dict(rows[0]) if rows else None

            def upsert(table, row, keys):
                old = read(table, {k: row[k] for k in keys})
                if old and all(norm(old.get(k)) == norm(v) for k, v in row.items()):
                    return
                if not args.apply:
                    changes.append({'table': table, 'operation': 'update' if old else 'insert'})
                    return
                rid = old['id'] if old else base + len(changes) + 1
                if old:
                    cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [rid])
                else:
                    row = {'id': rid, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
                changes.append({'table': table, 'before': norm(old), 'after': norm(read(table, {'id': rid}))})

            if args.rollback:
                saved = json.loads(BACKUP.read_text())['changes']
                cur.execute("select id from zz_user_role where application_id='hr' and role_id in ('hr_manager','hr_general_manager') limit 1")
                assert not cur.fetchone(), 'New roles have members: use forward repair'
                with connect(CONFIG['hr.bootstrap']['business']) as business:
                    with business.cursor() as scope:
                        scope.execute("select id from hr_employee_scope where role_id in ('hr_manager','hr_general_manager') limit 1")
                        assert not scope.fetchone(), 'New roles have data scopes: use forward repair'
                for item in saved:
                    assert norm(read(item['table'], {'id': item['after']['id']})) == item['after'], 'Metadata changed: use forward repair'
                for item in reversed(saved):
                    if item['before']:
                        row = {k: v for k, v in item['before'].items() if k != 'id'}
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(item['table']), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [item['after']['id']])
                    else:
                        cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(item['table'])), [item['after']['id']])
                print(json.dumps({'mode': 'rollback-metadata', 'restored': len(saved), 'schemaRetained': True}))
                return

            for role, label in ROLES.items():
                upsert('zz_role', {'application_id': 'hr', 'role_id': role, 'role_name': label, 'is_sys': 0, 'role_lv': 10, 'role_memo': 'Offer固定角色审批；需维护审批流程角色成员'}, ['application_id', 'role_id'])
                upsert('zz_tenant_role', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role, 'status': 1}, ['tenant_id', 'application_id', 'role_id'])
            for seq, (action, label) in enumerate(ACTIONS.items()):
                color = 'primary' if action == 'submitApproval' else 'danger'
                upsert('zz_button', {'application_id': 'hr', 'button_id': action, 'button_name': label, 'button_label': label, 'button_event': action, 'button_type': color, 'button_idx': 1}, ['application_id', 'button_id'])
                upsert('zz_dataset', {'application_id': 'hr', 'model_id': 'offer', 'dataset_id': action, 'dataset_type': 'bean', 'dataset_desc': 'Offer固定角色审批 / ' + action}, ['application_id', 'model_id', 'dataset_id'])
                upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': 'offerList', 'button_id': action, 'label': label, 'event': action, 'type': color, 'seq': 920 + seq * 10, 'display_position': 0, 'open_type': 0, 'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
                upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'offerList', 'button_id': action, 'model_id': 'offer', 'dataset_id': action}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': 'offerList', 'button_id': action}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': 'offerList', 'button_id': 'approve', 'label': '审批通过'}, ['application_id', 'menu_id', 'button_id'])
            for role, buttons in {'hr_recruiter': ['submitApproval'], 'hr_approver': APPROVE, **{role: READ + APPROVE for role in ROLES}}.items():
                for button in buttons:
                    upsert('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role, 'menu_id': 'offerList', 'button_id': button}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                previous = json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else []
                merged = {(e['table'], e['after']['id']): e for e in previous}
                for item in changes:
                    key = item['table'], item['after']['id']
                    if key in merged:
                        merged[key]['after'] = item['after']
                    else:
                        merged[key] = item
                BACKUP.parent.mkdir(exist_ok=True)
                BACKUP.write_text(json.dumps({'changes': list(merged.values()), 'scope': 'zz/hr Offer roles and actions; no employee grants or business decisions changed'}, ensure_ascii=False, indent=2) + '\n')
                BACKUP.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'schemaReady': linked and reserved == 7 and scope_ready, 'metadataChanges': len(changes), 'employeeGrantsUnchanged': True}, ensure_ascii=False))


if __name__ == '__main__':
    main()
