"""Add arrangement send history and copy calendars; never dispatch messages or assign roles."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

TABLES = ('hr_meeting_arrangement_send', 'hr_meeting_arrangement_delivery', 'hr_meeting_copy_calendar')
COLUMNS = ('desired_send_id', 'synced_send_id')
MENU = 'meetingCopyView'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    missing, changes = [], []
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            for table in TABLES:
                cur.execute('select exists(select 1 from information_schema.tables where table_schema=current_user and table_name=%s)', (table,))
                if not cur.fetchone()[0]:
                    missing.append(table)
            for column in COLUMNS:
                cur.execute("select exists(select 1 from information_schema.columns where table_schema=current_user and table_name='hr_calendar_sync' and column_name=%s)", (column,))
                if not cur.fetchone()[0]:
                    missing.append('hr_calendar_sync.' + column)
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-arrangement-dispatch'))")
                cur.execute((ROOT / 'src/main/resources/db/meeting_arrangement_dispatch_schema.sql').read_text())
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute("set local lock_timeout='5s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-copy-view'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select {} from {} where {}').format(
                    sql.SQL(',').join(map(sql.Identifier, ['id', *row])), sql.Identifier(table),
                    sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1 or found and any(found[0][key] != value for key, value in row.items()):
                    raise RuntimeError('Metadata conflict: ' + table)
                if not found:
                    changes.append({'table': table, 'after': {'id': int(time.time()*1_000_000_000) + len(changes), **row}})

            ensure('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': MENU, 'menu_name': '会议安排抄送',
                   'menu_icon': 'DocumentCopy', 'parent_menu_id': 'myInterview', 'menu_tree': 'myInterview/' + MENU,
                   'menu_seq': 91, 'router_name': 'hr_' + MENU, 'router_path': '/meeting-copies/:sendId',
                   'component': 'recruitment/MeetingCopyDetail', 'busi_mode': 0, 'is_hidden': 1}, ['application_id', 'client', 'menu_id'])
            ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': MENU, 'button_id': 'detail', 'label': '查看抄送安排',
                   'event': 'detail', 'type': 'primary', 'seq': 10, 'display_position': 0, 'open_type': 0,
                   'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
            ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': MENU,
                   'button_id': 'detail'}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/meeting-arrangement-dispatch-{stamp}.json'
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'changes': changes}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']),
                                sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'missing': missing, 'metadataChanges': len(changes),
                      'employeeRolesChanged': False, 'messagesSent': False, 'rollback': 'Disable new entry and workers; retain receipts and additive schema.'}, ensure_ascii=False))


if __name__ == '__main__':
    main()
