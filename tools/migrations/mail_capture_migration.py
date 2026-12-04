"""Add mailbox capture schema and menus, disabled by default; never configure credentials or assign employees."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import leaf_navigation

TABLES = ['hr_mail_connection', 'hr_mail_credential', 'hr_mail_message', 'hr_mail_part', 'hr_mail_event', 'hr_mail_file_ticket']
FEATURES = [
    ('mailConnectionList', '邮箱采集配置', '/settings/mail-connections', 'settings/mail-connections/index', 'mailConnection', ['search', 'detail', 'save', 'test', 'folders', 'enable', 'disable', 'sync', 'resync', 'owners']),
    ('mailCaptureList', '邮箱采集记录', '/recruitment/mail-capture', 'recruitment/mail-capture/index', 'mailCapture', ['search', 'detail', 'retry', 'judge', 'transfer', 'download', 'jobs']),
]
LABELS = {'search': '查询', 'detail': '查看详情', 'save': '保存配置', 'test': '测试连接', 'folders': '读取文件夹', 'enable': '启用采集', 'disable': '停用采集', 'sync': '立即同步', 'resync': '重建起点', 'owners': '负责人选项', 'retry': '重试处理', 'judge': '人工判断', 'transfer': '转入收录', 'download': '查看附件', 'jobs': '岗位选项'}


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
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-mail-capture-schema'))")
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/mail_capture_schema.sql').read_text())
            cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name=any(%s) and column_name=any(%s) group by table_name", (TABLES, ['id', 'founder', 'founder_name', 'found_time', 'updater', 'updater_name', 'update_time']))
            present = dict(cur.fetchall())
            if args.apply:
                assert len(present) == 6 and all(v == 7 for v in present.values())
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-mail-capture-metadata'))")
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

            for menu, label, path, component, model, buttons in FEATURES:
                upsert('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': menu, 'menu_name': label, 'router_name': 'hr_' + menu, 'router_path': path, 'component': component, 'busi_mode': 0, 'is_hidden': 0, **leaf_navigation(menu)}, ['application_id', 'client', 'menu_id'])
                upsert('zz_model', {'application_id': 'hr', 'model_id': model, 'model_name': label}, ['application_id', 'model_id'])
                for index, button in enumerate(buttons):
                    dataset = 'list' if button == 'search' else button
                    # Do not modify shared button definitions owned by other modules.
                    cur.execute("select id from zz_button where application_id='hr' and button_id=%s", (button,))
                    if not cur.fetchone():
                        upsert('zz_button', {'application_id': 'hr', 'button_id': button, 'button_name': LABELS[button], 'button_label': LABELS[button], 'button_event': button, 'button_icon': 'Message', 'button_type': 'primary', 'button_idx': index + 1}, ['application_id', 'button_id'])
                    upsert('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button, 'label': LABELS[button], 'event': button, 'icon': 'Message', 'type': 'primary', 'seq': (index + 1) * 10, 'display_position': 1 if button == 'search' else 0, 'open_type': 0, 'op': 0, 'no_auth': 0, 'link': 0, 'text': 0}, ['application_id', 'menu_id', 'button_id'])
                    upsert('zz_dataset', {'application_id': 'hr', 'model_id': model, 'dataset_id': dataset, 'dataset_type': 'sql' if dataset == 'list' else 'bean', 'dataset_desc': label + ' / ' + dataset}, ['application_id', 'model_id', 'dataset_id'])
                    upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': menu, 'button_id': button, 'model_id': model, 'dataset_id': dataset}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                    upsert('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            upsert('zz_dataset', {'application_id': 'hr', 'model_id': 'mailCapture', 'dataset_id': 'connections', 'dataset_type': 'bean', 'dataset_desc': '当前员工有权处理的采集邮箱选项'}, ['application_id', 'model_id', 'dataset_id'])
            upsert('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'mailCaptureList', 'button_id': 'search', 'model_id': 'mailCapture', 'dataset_id': 'connections'}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
            # Business grants and real employee assignments are intentionally not changed.
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / '.local' / ('mail-capture-migration-' + stamp + '.json')
                backup.parent.mkdir(parents=True, exist_ok=True)
                backup.write_text(json.dumps(changes, ensure_ascii=False, default=str, indent=2) + '\n')
                backup.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'tablesPresent': len(present), 'tablesToCreate': 6 - len(present), 'metadataChanges': len(changes), 'mailboxesEnabled': False, 'employeeGrantsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
