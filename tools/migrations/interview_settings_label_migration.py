"""Rename personal interview settings labels only; preserve routing, data and permissions."""
import argparse
import json
from psycopg2 import sql
from tools.migrations.init_platform import ROOT, CONFIG, connect

BACKUP = ROOT / '.local/interview-settings-label.json'
TARGETS = (
    ('zz_menu', 'menu_name', {'application_id': 'hr', 'client': 'qw', 'menu_id': 'myAvailability'}, '面试设置'),
    ('zz_menu_button', 'label', {'application_id': 'hr', 'menu_id': 'myAvailability', 'button_id': 'save'}, '保存面试设置'),
)


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    changes = []
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-interview-settings-label',))

            def read(table, field, keys):
                cur.execute(sql.SQL('select id,{} from {} where {} for update').format(
                    sql.Identifier(field), sql.Identifier(table),
                    sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), list(keys.values()))
                rows = cur.fetchall()
                assert len(rows) == 1, 'Expected exactly one interview settings metadata row'
                return rows[0]

            def write(change, value):
                cur.execute(sql.SQL('update {} set {}=%s where id=%s').format(
                    sql.Identifier(change['table']), sql.Identifier(change['field'])), (value, change['id']))
                assert cur.rowcount == 1

            if args.rollback:
                saved = json.loads(BACKUP.read_text())['changes']
                for change in saved:
                    assert any(change['table'] == t and change['field'] == f and change['keys'] == k and change['after'] == label for t, f, k, label in TARGETS)
                    row_id, current = read(change['table'], change['field'], change['keys'])
                    assert str(row_id) == change['id'] and current == change['after'], 'Labels changed after migration; review rollback conflict'
                for change in saved:
                    write(change, change['before'])
                print(json.dumps({'mode': 'rollback', 'restoredLabels': len(saved), 'permissionsChanged': False}, ensure_ascii=False))
                return

            for table, field, keys, label in TARGETS:
                row_id, current = read(table, field, keys)
                if current != label:
                    changes.append({'table': table, 'field': field, 'keys': keys, 'id': str(row_id), 'before': current, 'after': label})
            if args.apply and changes:
                if BACKUP.exists():
                    saved = json.loads(BACKUP.read_text())['changes']
                    for change in changes:
                        assert change in saved, 'Existing backup differs; review metadata changes before applying'
                else:
                    BACKUP.parent.mkdir(exist_ok=True)
                    BACKUP.write_text(json.dumps({'changes': changes}, ensure_ascii=False, indent=2) + '\n')
                    BACKUP.chmod(0o600)
                for change in changes:
                    write(change, change['after'])
            print(json.dumps({'mode': 'apply' if args.apply else 'check', 'changedLabels': len(changes), 'menuName': '面试设置', 'saveLabel': '保存面试设置', 'permissionsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
