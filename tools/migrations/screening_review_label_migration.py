"""Rename the existing screening action; preserve its ID, bindings and permissions."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/screening-review-label.json'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute("select id,label from zz_menu_button where application_id='hr' and menu_id='applicationList' and button_id='audit' for update")
            rows = cur.fetchall()
            assert len(rows) == 1, 'Expected one application screening action'
            action_id, before = rows[0]
            changed = before != '初筛复核'
            if args.apply and changed:
                if not BACKUP.exists():
                    BACKUP.parent.mkdir(exist_ok=True)
                    BACKUP.write_text(json.dumps({'id': action_id, 'beforeLabel': before, 'afterLabel': '初筛复核'}, ensure_ascii=False, indent=2) + '\n')
                    BACKUP.chmod(0o600)
                cur.execute('update zz_menu_button set label=%s where id=%s', ('初筛复核', action_id))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'changed': changed, 'label': '初筛复核', 'permissionsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
