"""Register the SMS draft settings page and encrypted storage; never send SMS or assign users."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import leaf_navigation


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("set local lock_timeout='10s'")
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-sms-configuration-schema'))")
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/sms_configuration_schema.sql').read_text())
            cur.execute("select count(*) from information_schema.tables where table_schema='hr' and table_name='hr_sms_configuration'")
            table_present = cur.fetchone()[0] == 1
            if args.apply:
                assert table_present
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute("set local lock_timeout='10s'")
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-sms-configuration-metadata'))")
            sequence = 0

            def upsert(table, row, keys):
                nonlocal sequence
                where = sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), where), [row[k] for k in keys])
                matches = cur.fetchall()
                assert len(matches) <= 1, 'Duplicate metadata'
                before = dict(matches[0]) if matches else None
                if before and all(before.get(k) == v for k, v in row.items()):
                    return
                after = None
                if args.apply:
                    if before:
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [before['id']])
                        after = {**before, **row}
                    else:
                        sequence += 1
                        after = {'id': base + sequence, **row}
                        cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, after)), sql.SQL(',').join(sql.Placeholder() for _ in after)), list(after.values()))
                changes.append({'table': table, 'before': before, 'after': after, 'key': {k: row[k] for k in keys}})


            menu = 'smsSettings'
            upsert('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': menu, 'menu_name': '短信配置', 'router_name': 'hr_' + menu, 'router_path': '/settings/sms', 'component': 'settings/sms/index', 'busi_mode': 0, 'is_hidden': 0, **leaf_navigation(menu)}, ['application_id', 'client', 'menu_id'])
            upsert('zz_model', {'application_id': 'hr', 'model_id': menu, 'model_name': '短信配置'}, ['application_id', 'model_id'])
            for index, (button, dataset, label) in enumerate([('search', 'detail', '查询配置'), ('save', 'save', '保存配置')]):
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", (button,))
                if not cur.fetchone():
                    upsert('zz_button', {'application_id': 'hr', 'button_id': button, 'button_name': label, 'button_label': label, 'button_event': button, 'button_icon': 'Edit', 'button_type': 'primary', 'button_idx': index + 1}, ['application_id', 'button_id'])
                upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button, 'label': label, 'event': button, 'icon': 'Search' if button == 'search' else 'Edit', 'type': 'primary', 'seq': (index + 1) * 10, 'display_position': 1 if button == 'search' else 0, 'open_type': 0, 'op': 0, 'no_auth': 0, 'link': 0, 'text': 0}, ['application_id', 'menu_id', 'button_id'])
                upsert('zz_dataset', {'application_id': 'hr', 'model_id': menu, 'dataset_id': dataset, 'dataset_type': 'bean', 'dataset_desc': '短信配置 / ' + dataset}, ['application_id', 'model_id', 'dataset_id'])
                upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': menu, 'button_id': button, 'model_id': menu, 'dataset_id': dataset}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
                cur.execute("select id from zz_role where application_id='hr' and role_id='hr_settings'")
                assert cur.fetchone(), 'Existing settings role missing'
                upsert('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': 'hr_settings', 'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / '.local' / ('sms-settings-metadata-' + stamp + '.json')
                backup.parent.mkdir(parents=True, exist_ok=True)
                backup.write_text(json.dumps(changes, ensure_ascii=False, default=str, indent=2) + '\n')
                backup.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'tablePresent': table_present, 'metadataChanges': len(changes), 'employeeAssignmentsChanged': False, 'smsSent': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
