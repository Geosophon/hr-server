"""Remove obsolete scope management metadata. Historical business rows are retained."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect
from psycopg2.extras import RealDictCursor

BACKUP = ROOT / '.local/remove-employee-scope.json'
MENU_TABLES = ('zz_permission', 'zz_tenant_menu_button', 'zz_menu_button_op', 'zz_menu_button', 'zz_menu')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-remove-employee-scope',))
            for table in MENU_TABLES:
                cur.execute(f"select * from {table} where application_id='hr' and menu_id='recruitmentAccess' for update")
                rows = [dict(row) for row in cur.fetchall()]
                if rows:
                    changes.append({'table': table, 'rows': rows})
            for table in ('zz_dataset', 'zz_model'):
                cur.execute(f"select * from {table} where application_id='hr' and model_id='employeeScope' for update")
                rows = [dict(row) for row in cur.fetchall()]
                if rows:
                    changes.append({'table': table, 'rows': rows})
            if args.apply and changes:
                BACKUP.parent.mkdir(exist_ok=True)
                previous = json.loads(BACKUP.read_text()) if BACKUP.exists() else []
                BACKUP.write_text(json.dumps(previous + changes, ensure_ascii=False, indent=2, default=str) + '\n')
                BACKUP.chmod(0o600)
                for entry in changes:
                    table = entry['table']
                    ids = [row['id'] for row in entry['rows']]
                    cur.execute(f'delete from {table} where id=any(%s)', (ids,))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'removedRows': sum(len(x['rows']) for x in changes), 'businessDataChanged': False}))


if __name__ == '__main__':
    main()
