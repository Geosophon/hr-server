"""Add meeting send confirmation fields and HR actions; never send or assign employee roles."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

COLUMNS = {
    'hr_appointment': ['meeting_provider'],
    'hr_meeting_task': ['provider', 'provider_context', 'preview_payload', 'send_state', 'send_confirmed_by', 'send_confirmed_at'],
    'hr_calendar_sync': ['desired_dispatch_id', 'synced_dispatch_id'],
}
OPERATIONS = [('meetingPreview', '查看会议发送预览'), ('confirmMeetingSend', '确认发送会议安排')]
MEETING_ACTIONS = ('autoMeeting', 'meetingPreview', 'confirmMeetingSend', 'meetingReconcile')


def recruiter_meeting_permissions(permission):
    scope = ('tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id')
    if tuple(permission.get(key) for key in scope) != ('zz', 'hr', 'hr_recruiter', 'appointmentList', 'meeting'):
        raise ValueError('Only an existing HR recruiter meeting permission can be extended')
    template = {key: value for key, value in permission.items() if key != 'id'}
    return [{**template, 'button_id': button} for button in MEETING_ACTIONS]


def with_wecom_api(capabilities):
    if not isinstance(capabilities, str) or not capabilities.strip():
        raise ValueError('Existing connection capabilities must be explicitly configured')
    return capabilities if 'API' in {value.strip() for value in capabilities.split(',')} else capabilities + ',API'


def norm(value):
    return json.loads(json.dumps(value, default=str, ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--enable-wecom-api', action='store_true', help='Explicitly append API to the existing enabled zz WeCom connection; requires its HR application to declare MEETING and SCHEDULE')
    args = parser.parse_args()
    missing = []
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            for table, columns in COLUMNS.items():
                cur.execute("select column_name from information_schema.columns where table_schema='hr' and table_name=%s", (table,))
                found = {row[0] for row in cur.fetchall()}
                missing.extend(f'{table}.{column}' for column in columns if column not in found)
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-dispatch-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/meeting_dispatch_schema.sql').read_text())
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-dispatch-metadata'))")

            def read(table, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), list(keys.values()))
                rows = cur.fetchall()
                assert len(rows) <= 1, 'Duplicate metadata'
                return dict(rows[0]) if rows else None

            def upsert(table, row, keys):
                before = read(table, {k: row[k] for k in keys})
                if before and all(norm(before.get(k)) == norm(v) for k, v in row.items()):
                    return
                after = {**(before or {'id': base + len(changes) + 1}), **row}
                if args.apply:
                    if before:
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [before['id']])
                    else:
                        cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, after)), sql.SQL(',').join(sql.Placeholder() for _ in after)), list(after.values()))
                changes.append({'table': table, 'before': norm(before), 'after': norm(after)})

            for button, label in OPERATIONS:
                upsert('zz_dataset', {'application_id': 'hr', 'model_id': 'recruitment', 'dataset_id': button, 'dataset_type': 'bean', 'dataset_desc': label}, ['application_id', 'model_id', 'dataset_id'])
                if not read('zz_button', {'application_id': 'hr', 'button_id': button}):
                    template = read('zz_button', {'application_id': 'hr', 'button_id': 'autoMeeting'})
                    assert template, 'Run unified_interview_migration first'
                    row = {k: v for k, v in template.items() if k != 'id'}
                    row.update(button_id=button, button_name=label, button_label=label, button_event=button)
                    upsert('zz_button', row, ['application_id', 'button_id'])
                template = read('zz_menu_button', {'application_id': 'hr', 'menu_id': 'appointmentList', 'button_id': 'autoMeeting'})
                assert template
                row = {k: v for k, v in template.items() if k != 'id'}
                row.update(button_id=button, label=label, event=button, display_position=0, no_auth=0)
                upsert('zz_menu_button', row, ['application_id', 'menu_id', 'button_id'])
                upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'appointmentList', 'button_id': button, 'model_id': 'recruitment', 'dataset_id': button}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': 'appointmentList', 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
                # Only extend roles that already have automatic meeting generation; no employee assignments.
                cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' and menu_id='appointmentList' and button_id='autoMeeting'")
                for permission in cur.fetchall():
                    row = {k: v for k, v in dict(permission).items() if k != 'id'}
                    row['button_id'] = button
                    upsert('zz_permission', row, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            # These actions are used inside the existing meeting dialog. Extend only
            # the recruiter role that already has that dialog; never assign users.
            cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' and role_id='hr_recruiter' and menu_id='appointmentList' and button_id='meeting'")
            for permission in cur.fetchall():
                for row in recruiter_meeting_permissions(dict(permission)):
                    assert read('zz_menu_button', {'application_id': 'hr', 'menu_id': 'appointmentList', 'button_id': row['button_id']}), 'Run unified_interview_migration first'
                    upsert('zz_permission', row, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.enable_wecom_api:
                fields = 'id,tenant_id,provider_type,is_enabled,capabilities,update_time'
                cur.execute(f"select {fields} from zz_ext_connection where tenant_id='zz' and provider_type='wecom' and is_enabled=1" + (' for update' if args.apply else ''))
                connections = cur.fetchall()
                assert len(connections) == 1, 'Expected one enabled zz WeCom connection'
                before = dict(connections[0])
                cur.execute("select config_json from zz_ext_auth_client where tenant_id='zz' and connection_id=%s and client_code='hr' and is_enabled=1", (before['id'],))
                apps = cur.fetchall()
                assert len(apps) == 1, 'Expected one enabled HR application on the existing connection'
                config = apps[0]['config_json']
                config = json.loads(config) if isinstance(config, str) else config or {}
                assert {'MEETING', 'SCHEDULE'} <= set(config.get('apiCapabilities', [])), 'HR application must already declare meeting and schedule capabilities'
                capabilities = with_wecom_api(before['capabilities'])
                if capabilities != before['capabilities']:
                    after = {**before, 'capabilities': capabilities}
                    if args.apply:
                        cur.execute(f"update zz_ext_connection set capabilities=%s,update_time=current_timestamp where id=%s and tenant_id='zz' and provider_type='wecom' and is_enabled=1 and capabilities=%s returning {fields}", (capabilities, before['id'], before['capabilities']))
                        updated = cur.fetchone()
                        assert updated, 'WeCom connection changed during migration'
                        after = dict(updated)
                    changes.append({'table': 'zz_ext_connection', 'before': norm(before), 'after': norm(after)})
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/meeting-dispatch-metadata-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                backup.write_text(json.dumps({'scope': 'zz/hr, no personnel grants or external sends', 'changes': changes}, ensure_ascii=False, indent=2) + '\n')
                backup.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'target': 'configured development business and platform schemas', 'missingColumns': missing, 'metadataChanges': len(changes), 'rolePermissionChanges': sum(change['table'] == 'zz_permission' for change in changes), 'wecomConnectionChanges': sum(change['table'] == 'zz_ext_connection' for change in changes), 'externalSends': 0}, ensure_ascii=False))


if __name__ == '__main__':
    main()
