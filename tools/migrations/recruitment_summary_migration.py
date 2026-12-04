"""Register the recruitment summary menus and order. Default mode is a read-only preview."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import time

APPLICATION = 'hr'
CLIENT = 'qw'
TENANT = 'zz'
PARENT = 'reportManagement'
REPORT = 'recruitmentSummary'
SCOPE = 'hr-recruitment-summary-v1'
LEGACY_REPORT_SEQUENCE = 85
REPORT_SEQUENCE = 35


def metadata():
    menu = dict(application_id=APPLICATION, client=CLIENT, busi_mode=0, is_hidden=0)
    menu_keys = ('application_id', 'client', 'menu_id')
    button_keys = ('application_id', 'menu_id', 'button_id')
    yield 'zz_menu', dict(menu, menu_id=PARENT, menu_name='报表管理', menu_icon='DataAnalysis', parent_menu_id='',
                          menu_tree=PARENT, menu_seq=REPORT_SEQUENCE, router_name='hrReportManagement', router_path='/reports', component='Layout'), menu_keys
    yield 'zz_menu', dict(menu, menu_id=REPORT, menu_name='招聘信息汇总表', menu_icon='Document', parent_menu_id=PARENT,
                          menu_tree=f'{PARENT}/{REPORT}', menu_seq=10, router_name='hr_recruitmentSummary',
                          router_path='/reports/recruitment-summary', component='reports/RecruitmentSummary'), menu_keys
    for button, label, icon, sequence in [('search', '查询', 'Search', 10), ('export', '导出 Excel', 'Download', 20)]:
        yield 'zz_button', dict(application_id=APPLICATION, button_id=button, button_name=label,
                                button_label=label, button_event=button, button_icon=icon, button_type='primary', button_idx=sequence), ('application_id', 'button_id')
        yield 'zz_menu_button', dict(application_id=APPLICATION, menu_id=REPORT, button_id=button,
                                     label=label, event=button, icon=icon, type='primary', seq=sequence,
                                     display_position=1, open_type=0, no_auth=0), button_keys
        yield 'zz_tenant_menu_button', dict(tenant_id=TENANT, application_id=APPLICATION, client=CLIENT,
                                            menu_id=REPORT, button_id=button), ('tenant_id', 'client') + button_keys


def changes_for(cursor, sql):
    changes = []
    for table, row, keys in metadata():
        condition = sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)
        cursor.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), condition), [row[k] for k in keys])
        found = cursor.fetchall()
        if len(found) > 1:
            raise RuntimeError(f'Duplicate metadata for {table}: {tuple(row[k] for k in keys)}')
        if found:
            if table == 'zz_menu' and row['menu_id'] == PARENT:
                original = dict(row, menu_seq=LEGACY_REPORT_SEQUENCE)
                if all(found[0].get(k) == v for k, v in original.items()):
                    changes.append({
                        'table': table, 'row': {'id': found[0]['id'], **row},
                        'previousMenuSeq': LEGACY_REPORT_SEQUENCE,
                    })
                    continue
            if table != 'zz_button' and any(found[0].get(k) != v for k, v in row.items()):
                raise RuntimeError(f'Existing metadata differs for {table}: {tuple(row[k] for k in keys)}')
            continue
        changes.append({'table': table, 'row': {'id': time.time_ns() + len(changes), **row}})
    return changes


def set_report_sequence(cursor, menu_id, previous, sequence):
    cursor.execute(
        'update zz_menu set menu_seq=%s where id=%s and application_id=%s and client=%s and menu_id=%s and parent_menu_id=%s and menu_seq=%s',
        (sequence, menu_id, APPLICATION, CLIENT, PARENT, '', previous),
    )
    if cursor.rowcount != 1:
        raise RuntimeError('Report menu sequence has changed')


def rollback(cursor, sql, path):
    snapshot = json.loads(path.read_text(encoding='utf-8'))
    if snapshot.get('scope') != SCOPE:
        raise RuntimeError('Snapshot does not belong to the recruitment summary migration')
    definitions = [(table, row) for table, row, _ in metadata()]
    parent = next(row for table, row in definitions if table == 'zz_menu' and row['menu_id'] == PARENT)
    definitions.append(('zz_menu', dict(parent, menu_seq=LEGACY_REPORT_SEQUENCE)))
    if any('previousMenuSeq' not in change for change in snapshot['changes']):
        cursor.execute('select count(*) as n from zz_permission where application_id=%s and menu_id in (%s,%s)', (APPLICATION, PARENT, REPORT))
        if cursor.fetchone()['n']:
            raise RuntimeError('Remove report role grants before rolling back menu metadata')
    for change in reversed(snapshot['changes']):
        table, row = change['table'], change['row']
        record = {k: v for k, v in row.items() if k != 'id'}
        if (table, record) not in definitions or not isinstance(row.get('id'), int):
            raise RuntimeError('Unexpected metadata in rollback snapshot')
        previous = change.get('previousMenuSeq')
        if 'previousMenuSeq' in change:
            if table != 'zz_menu' or record != parent or previous != LEGACY_REPORT_SEQUENCE:
                raise RuntimeError('Unexpected report menu sequence in rollback snapshot')
            set_report_sequence(cursor, row['id'], REPORT_SEQUENCE, previous)
            continue
        cursor.execute(sql.SQL('select * from {} where id=%s for update').format(sql.Identifier(table)), [row['id']])
        current = cursor.fetchone()
        if current is None:
            continue
        if any(current.get(k) != v for k, v in row.items()):
            raise RuntimeError('Metadata was modified after creation')
        if table == 'zz_button':
            cursor.execute('select count(*) as n from zz_menu_button where application_id=%s and button_id=%s', (APPLICATION, row['button_id']))
            if cursor.fetchone()['n']:
                continue
        if table == 'zz_menu':
            cursor.execute('select count(*) as n from zz_menu where application_id=%s and client=%s and parent_menu_id=%s', (APPLICATION, CLIENT, row['menu_id']))
            if cursor.fetchone()['n']:
                raise RuntimeError('Menu now has additional child entries')
        cursor.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(table)), [row['id']])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply', action='store_true')
    mode.add_argument('--rollback', type=Path, metavar='SNAPSHOT')
    args = parser.parse_args()

    from psycopg2 import sql
    from psycopg2.extras import RealDictCursor
    from tools.migrations.init_platform import CONFIG, ROOT, connect

    with closing(connect(CONFIG['anyline']['datasource'])) as db, db, db.cursor(cursor_factory=RealDictCursor) as cursor:
        if not (args.apply or args.rollback):
            cursor.execute('set transaction read only')
        cursor.execute('select current_user as username, current_schema() as schema')
        if dict(cursor.fetchone()) != {'username': CONFIG["anyline"]["datasource"]["username"], 'schema': CONFIG["anyline"]["datasource"]["username"]}:
            raise RuntimeError('Unexpected platform database identity')
        cursor.execute("set local lock_timeout='5s'")
        cursor.execute("set local statement_timeout='30s'")
        if args.apply or args.rollback:
            cursor.execute('select pg_advisory_xact_lock(hashtext(%s))', [SCOPE])
        if args.rollback:
            rollback(cursor, sql, args.rollback)
            print(json.dumps({'mode': 'rollback'}))
            return
        changes = changes_for(cursor, sql)
        snapshot = None
        if args.apply and changes:
            snapshot = ROOT / '.local' / f'recruitment-summary-{time.time_ns()}.json'
            snapshot.parent.mkdir(exist_ok=True)
            with snapshot.open('x', encoding='utf-8') as stream:
                snapshot.chmod(0o600)
                json.dump({'scope': SCOPE, 'changes': changes}, stream, ensure_ascii=False, indent=2)
            for change in changes:
                row = change['row']
                if 'previousMenuSeq' in change:
                    set_report_sequence(cursor, row['id'], change['previousMenuSeq'], row['menu_seq'])
                else:
                    cursor.execute(sql.SQL('insert into {} ({}) values ({})').format(
                        sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
        print(json.dumps({'mode': 'apply' if args.apply else 'preview', 'changes': changes,
                          'snapshot': str(snapshot) if snapshot else None, 'roleGrantsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
