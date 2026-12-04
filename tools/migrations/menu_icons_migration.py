"""Update only hr/qw menu icons; preserve routes, hierarchy and grants."""
import argparse
import json
import os
from collections import defaultdict
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import MENU_ICONS

SNAPSHOT = ROOT / '.local/menu-icons-migration.json'


def validate(rows):
    menus = {row['menu_id']: row for row in rows}
    assert len(menus) == len(rows), 'Duplicate menu IDs'
    levels = defaultdict(dict)

    def depth(code, ancestors=()):
        assert code not in ancestors, 'Menu cycle'
        parent = menus[code]['parent_menu_id']
        if not parent:
            return 0
        assert parent in menus, 'Missing parent: ' + code
        return 1 + depth(parent, (*ancestors, code))

    for row in rows:
        if row['is_hidden']:
            continue
        code, icon = row['menu_id'], row['menu_icon']
        assert icon, 'Missing icon: ' + code
        peers = levels[depth(code)]
        assert icon not in peers, f'Duplicate icon: {peers.get(icon)} / {code}'
        peers[icon] = code
    return {level + 1: len(peers) for level, peers in levels.items()}


def main():
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--apply', action='store_true')
    modes.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u, current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-navigation',))
            cur.execute("select * from zz_menu where application_id='hr' and client='qw' for update")
            original = [dict(row) for row in cur.fetchall()]
            if args.rollback:
                changes = json.loads(SNAPSHOT.read_text())['changes']
                by_id = {str(row['id']): row for row in original}
                for change in changes:
                    row = by_id.get(str(change['id']))
                    assert row and row['menu_id'] == change['menuId'], 'Rollback menu conflict'
                    assert row['menu_icon'] == change['after'], 'Rollback icon conflict'
                for change in changes:
                    cur.execute("update zz_menu set menu_icon=%s where id=%s and application_id='hr' and client='qw'",
                                (change['before'], change['id']))
                print(json.dumps({'mode': 'rollback', 'restoredIcons': len(changes)}))
                return
            proposed = [{**row, 'menu_icon': MENU_ICONS.get(row['menu_id'], row['menu_icon'])} for row in original]
            levels = validate(proposed)
            changes = [{'id': str(before['id']), 'menuId': before['menu_id'],
                        'before': before['menu_icon'], 'after': after['menu_icon']}
                       for before, after in zip(original, proposed) if before['menu_icon'] != after['menu_icon']]
            if args.apply and changes:
                previous = json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
                merged = {change['id']: change for change in previous}
                for change in changes:
                    if change['id'] in merged:
                        merged[change['id']]['after'] = change['after']
                    else:
                        merged[change['id']] = change
                SNAPSHOT.parent.mkdir(exist_ok=True)
                temporary = SNAPSHOT.with_suffix('.tmp')
                temporary.write_text(json.dumps({'scope': 'hr/qw menu_icon only', 'changes': list(merged.values())},
                                                ensure_ascii=False, indent=2) + '\n')
                temporary.chmod(0o600)
                os.replace(temporary, SNAPSHOT)
                for change in changes:
                    cur.execute("update zz_menu set menu_icon=%s where id=%s and application_id='hr' and client='qw'",
                                (change['after'], change['id']))
                    assert cur.rowcount == 1
                cur.execute("select * from zz_menu where application_id='hr' and client='qw'")
                actual = [dict(row) for row in cur.fetchall()]
                assert {str(row['id']): row for row in actual} == {str(row['id']): row for row in proposed}, 'Unexpected menu changes'
                validate(actual)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'changedIcons': len(changes),
                      'visibleMenusByLevel': levels, 'changes': changes}, ensure_ascii=False))


if __name__ == '__main__':
    main()
