"""Preview or apply additive screening evolution schema and exact menu button metadata."""
import argparse
import datetime
import json
import time
from contextlib import closing

from psycopg2 import sql
from tools.migrations.init_platform import ROOT, CONFIG, connect

ACTIONS = {
    'evolutionDetail': '每周自进化', 'evolutionSave': '保存复盘配置',
    'evolutionRuns': '复盘历史', 'evolutionRunDetail': '复盘详情',
    'evolutionTrigger': '排队复盘', 'evolutionRestore': '恢复初筛版本',
}
TABLES = ('hr_screening_evolution_config', 'hr_screening_evolution_run',
          'hr_screening_evolution_case', 'hr_screening_evolution_run_case', 'hr_screening_evolution_probe')


def business(cur, apply=False):
    cur.execute('select current_user,current_schema()')
    if cur.fetchone() != ('hr', 'hr'):
        raise RuntimeError('Expected the explicitly configured hr business schema')
    counts = {}
    for table in ('hr_agent', 'hr_agent_version', 'hr_ai_execution', 'hr_interview_result'):
        cur.execute(sql.SQL('select count(*) from {}').format(sql.Identifier(table)))
        counts[table] = cur.fetchone()[0]
    cur.execute("select table_name from information_schema.tables where table_schema=current_schema() and table_name=any(%s)", (list(TABLES),))
    present = sorted(row[0] for row in cur.fetchall())
    if apply:
        cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-screening-evolution-schema-v1',))
        cur.execute((ROOT / 'src/main/resources/db/screening_evolution_schema.sql').read_text())
        for table, count in counts.items():
            cur.execute(sql.SQL('select count(*) from {}').format(sql.Identifier(table)))
            if cur.fetchone()[0] != count:
                raise RuntimeError('Business history changed during schema migration')
    return {'existingTables': present, 'missingTables': sorted(set(TABLES) - set(present)), 'preservedCounts': counts}


def metadata(cur, apply=False):
    cur.execute('select current_user,current_schema()')
    if cur.fetchone() != (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"]):
        raise RuntimeError('Expected the explicitly configured platform metadata schema')
    if apply:
        cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-screening-evolution-metadata-v1',))
    changes = []
    base = int(time.time() * 1000) * 1000000

    def ensure(table, values, keys):
        query = sql.SQL('select id from {} where {}').format(sql.Identifier(table),
            sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys))
        cur.execute(query, [values[key] for key in keys])
        existing = cur.fetchall()
        if len(existing) > 1:
            raise RuntimeError('Duplicate metadata rows require inspection')
        if not existing:
            changes.append({'table': table, 'row': {'id': base + len(changes) + 1, **values}})

    for index, (action, label) in enumerate(ACTIONS.items()):
        ensure('zz_button', {'application_id': 'hr', 'button_id': action, 'button_name': label,
            'button_label': label, 'button_event': action, 'button_type': 'primary', 'button_idx': 450 + index},
            ['application_id', 'button_id'])
        ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': 'agentList', 'button_id': action,
            'label': label, 'event': action, 'seq': 450 + index, 'display_position': 0,
            'open_type': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
        ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
            'menu_id': 'agentList', 'button_id': action}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
    if apply and changes:
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        backup = ROOT / '.local' / f'screening-evolution-metadata-{stamp}.json'
        backup.parent.mkdir(exist_ok=True)
        with backup.open('x', encoding='utf-8') as stream:
            backup.chmod(0o600)
            json.dump({'changes': changes}, stream, ensure_ascii=False, indent=2)
        for change in changes:
            values = change['row']
            cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']),
                sql.SQL(',').join(map(sql.Identifier, values)), sql.SQL(',').join(sql.Placeholder() for _ in values)), list(values.values()))
    return changes


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        with db.cursor() as cur:
            result = business(cur, args.apply)
    with closing(connect(CONFIG['anyline']['datasource'])) as db, db:
        with db.cursor() as cur:
            changes = metadata(cur, args.apply)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'business': result,
        'metadataChanges': len(changes), 'actions': ACTIONS, 'roleGrantsChanged': 0}, ensure_ascii=False))


if __name__ == '__main__':
    main()
