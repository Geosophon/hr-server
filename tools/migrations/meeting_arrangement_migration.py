"""Add company/meeting addresses and rename the existing meeting action; no permissions or messages."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/meeting-arrangement-label.json'
COLUMNS = (('hr_company_profile', 'addresses'), ('hr_appointment', 'meeting_address'))


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply', action='store_true')
    mode.add_argument('--rollback-label', action='store_true')
    args = parser.parse_args()
    missing = []
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='90s'")
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            for table, column in COLUMNS:
                cur.execute('select exists(select 1 from information_schema.columns where table_schema=current_user and table_name=%s and column_name=%s)', (table, column))
                if not cur.fetchone()[0]:
                    missing.append(f'{table}.{column}')
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-arrangement-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/meeting_arrangement_schema.sql').read_text())
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='90s'")
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-meeting-arrangement-label'))")
            cur.execute("select id,label from zz_menu_button where application_id='hr' and menu_id='appointmentList' and button_id='meeting' for update")
            rows = cur.fetchall()
            assert len(rows) == 1, 'Expected one existing meeting action'
            row_id, label = rows[0]
            if args.rollback_label:
                saved = json.loads(BACKUP.read_text())
                assert str(row_id) == saved['id'] and label == saved['after'], 'Label changed; review rollback conflict'
                cur.execute('update zz_menu_button set label=%s where id=%s', (saved['before'], row_id))
            elif args.apply and label != '会议安排':
                saved = {'id': str(row_id), 'before': label, 'after': '会议安排'}
                if BACKUP.exists():
                    assert json.loads(BACKUP.read_text()) == saved, 'Backup differs; review label changes'
                else:
                    BACKUP.parent.mkdir(exist_ok=True)
                    BACKUP.write_text(json.dumps(saved, ensure_ascii=False, indent=2) + '\n')
                    BACKUP.chmod(0o600)
                cur.execute("update zz_menu_button set label='会议安排' where id=%s", (row_id,))
    print(json.dumps({'mode': 'apply' if args.apply else 'rollback-label' if args.rollback_label else 'check', 'missingColumns': missing, 'labelNeedsChange': label != '会议安排', 'permissionsChanged': False, 'messagesSent': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
