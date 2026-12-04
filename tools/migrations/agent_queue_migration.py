"""Add durable agent queues and exact settings endpoints, preserving calls and personnel grants."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

ACTIONS = {
    'capacitySave': '保存并发设置', 'queue': '执行队列', 'taskCancel': '停止任务',
    'taskRetry': '重试调试任务', 'taskReconcile': '核对执行结果',
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    snapshot = ROOT / '.local' / 'agent-queue-migration.json'
    before = {'at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'metadata': []}
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select table_name,column_name from information_schema.columns where table_schema='hr' and table_name in ('hr_agent','hr_agent_step_execution','hr_agent_task','hr_ai_capacity_lease','hr_agent_operation') order by table_name,ordinal_position")
            before['schema'] = cur.fetchall()
            cur.execute("select count(*) from hr_agent_step_execution")
            count_before = cur.fetchone()[0]
            if args.apply:
                snapshot.parent.mkdir(exist_ok=True)
                if not snapshot.exists():
                    snapshot.write_text(json.dumps(before, ensure_ascii=False, default=str, indent=2) + '\n')
                    snapshot.chmod(0o600)
                cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-agent-queue-schema',))
                cur.execute((ROOT / 'src/main/resources/db/agent_queue_schema.sql').read_text())
                cur.execute("select count(*) from hr_agent_step_execution")
                assert cur.fetchone()[0] == count_before, 'Call history changed during schema migration'
                for table in ('hr_agent_task', 'hr_ai_capacity_lease', 'hr_agent_operation'):
                    cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name=%s and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time')", (table,))
                    assert cur.fetchone()[0] == 7
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-agent-queue-metadata',))
            def register(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), [row[k] for k in keys])
                existing = cur.fetchall()
                assert len(existing) <= 1
                if existing:
                    return
                changes.append({'table': table, 'row': row})
                if args.apply:
                    value = {'id': base + len(changes), **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, value)), sql.SQL(',').join(sql.Placeholder() for _ in value)), list(value.values()))
            for action, label in ACTIONS.items():
                register('zz_dataset', {'application_id': 'hr', 'model_id': 'agent', 'dataset_id': action, 'dataset_type': 'bean', 'dataset_desc': label}, ['application_id', 'model_id', 'dataset_id'])
                register('zz_button', {'application_id': 'hr', 'button_id': action, 'button_name': label, 'button_label': label, 'button_event': action, 'button_type': 'primary', 'button_idx': 10}, ['application_id', 'button_id'])
                register('zz_menu_button', {'application_id': 'hr', 'menu_id': 'agentList', 'button_id': action, 'label': label, 'event': action, 'seq': 150, 'display_position': 0, 'open_type': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id'])
                register('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'agentList', 'button_id': action, 'model_id': 'agent', 'dataset_id': action}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
                register('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': 'agentList', 'button_id': action}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
    if args.apply and changes:
        saved = json.loads(snapshot.read_text())
        saved['metadata'].extend(changes)
        snapshot.write_text(json.dumps(saved, ensure_ascii=False, default=str, indent=2) + '\n')
        snapshot.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'preservedCalls': count_before, 'metadataChanges': len(changes)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
