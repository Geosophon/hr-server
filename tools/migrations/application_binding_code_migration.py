"""Show binding codes and move their existing action into the application row. No new grants."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/application-binding-code-metadata.json'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select exists(select 1 from information_schema.columns where table_schema='hr' and table_name='hr_offline_resume' and column_name='claim_code')")
            column_present = cur.fetchone()[0]
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-application-binding-code-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/application_binding_code_schema.sql').read_text())
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-application-binding-code-metadata'))")
            cur.execute("select id,display_position,link,text from zz_menu_button where application_id='hr' and menu_id='applicationList' and button_id='offlineCode' for update")
            rows = cur.fetchall()
            assert len(rows) == 1, 'Run completion_migration first'
            row = rows[0]
            changed = tuple(row[1:]) != (2, 1, 1)
            if args.apply and changed:
                if not BACKUP.exists():
                    BACKUP.parent.mkdir(exist_ok=True)
                    BACKUP.write_text(json.dumps({'id': row[0], 'displayPosition': row[1], 'link': row[2], 'text': row[3]}, ensure_ascii=False, indent=2) + '\n')
                    BACKUP.chmod(0o600)
                cur.execute("update zz_menu_button set display_position=2,link=1,text=1 where id=%s", (row[0],))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'columnPresent': column_present or args.apply, 'metadataChanges': int(changed), 'personnelGrantsChanged': False}))


if __name__ == '__main__':
    main()
