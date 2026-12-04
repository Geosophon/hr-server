"""Set destructive HR button types to danger; preserve approval entry colors."""
import argparse
import json
from contextlib import closing

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

BACKUP = ROOT / '.local/button-colors-migration.json'
DANGER_BUTTONS = {
    'delete', 'remove', 'disable', 'reject', 'decline', 'rejectApproval',
    'returnApproval', 'revoke', 'offlineRevoke', 'offlineDelete', 'withdraw', 'close',
    'cancel', 'cancelProposal', 'cancelAcceptance', 'taskCancel',
}
TABLES = {'zz_menu_button': 'type', 'zz_button': 'button_type'}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    changes = []
    with closing(connect(CONFIG['anyline']['datasource'])) as db, db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-button-colors',))
            if args.rollback:
                changes = json.loads(BACKUP.read_text())['changes']
                for change in changes:
                    table, field = change['table'], change['field']
                    if TABLES.get(table) != field:
                        raise RuntimeError('Unexpected backup table or field')
                    cur.execute(sql.SQL('select {} as value from {} where application_id=%s and id=%s for update').format(
                        sql.Identifier(field), sql.Identifier(table)), ('hr', change['id']))
                    row = cur.fetchone()
                    if row is None or row['value'] != change['after']:
                        raise RuntimeError('Button color rollback conflict: ' + str(change['id']))
            else:
                for table, field in TABLES.items():
                    cur.execute(sql.SQL('select id,button_id,{} as value{} from {} where application_id=%s and button_id=any(%s) order by id for update').format(
                        sql.Identifier(field), sql.SQL(',menu_id') if table == 'zz_menu_button' else sql.SQL(''),
                        sql.Identifier(table)), ('hr', sorted(DANGER_BUTTONS)))
                    for row in cur.fetchall():
                        if row['value'] != 'danger':
                            changes.append({'table': table, 'field': field, 'id': row['id'],
                                            'menuId': row.get('menu_id'), 'buttonId': row['button_id'],
                                            'before': row['value'], 'after': 'danger'})
                if args.apply and changes:
                    saved = json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else []
                    merged = {(r['table'], r['id']): r for r in saved}
                    for change in changes:
                        merged.setdefault((change['table'], change['id']), change)
                    BACKUP.parent.mkdir(parents=True, exist_ok=True)
                    with BACKUP.open('w', encoding='utf-8') as backup:
                        BACKUP.chmod(0o600)
                        json.dump({'applicationId': 'hr', 'changes': list(merged.values())},
                                  backup, ensure_ascii=False, indent=2)
                        backup.write('\n')
            if args.apply or args.rollback:
                for change in changes:
                    target = change['before'] if args.rollback else change['after']
                    expected = change['after'] if args.rollback else change['before']
                    cur.execute(sql.SQL('update {} set {}=%s where application_id=%s and id=%s and {} is not distinct from %s').format(
                        sql.Identifier(change['table']), sql.Identifier(change['field']),
                        sql.Identifier(change['field'])), (target, 'hr', change['id'], expected))
                    if cur.rowcount != 1:
                        raise RuntimeError('Button color update conflict: ' + str(change['id']))
                    cur.execute(sql.SQL('select {} as value from {} where application_id=%s and id=%s').format(
                        sql.Identifier(change['field']), sql.Identifier(change['table'])), ('hr', change['id']))
                    if cur.fetchone()['value'] != target:
                        raise RuntimeError('Button color verification failed')
    print(json.dumps({'mode': 'rollback' if args.rollback else 'apply' if args.apply else 'check',
                      'changedRows': len(changes), 'changes': changes}, ensure_ascii=False))


if __name__ == '__main__':
    main()
