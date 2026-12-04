"""Remove reviewed localhost fixture models, retaining Ali Bailian and archived result/call content."""
import argparse
import datetime
import json
import os
import re
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo

from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

SCOPE = ('zz', 'hr')
KEEP_ID = 897798221154799616
EXPECTED_IDS = {
    897460200370929664, 897462558618353664, 897465831203078144,
    897484302934671360, 897806267507597312, 897810988402270208,
    897813387015675904, 897820886900989952, 897822839760543744,
    897823595184054272, 897823790827364352, 897844795893407744,
    897849449846988800, 898337374472835072, 898337880926654464,
    898339113573863424, 898343009738346496, 898343189363625984,
    898345892890333184, 898346102504886272,
}
TABLES = ['hr_llm_model', 'hr_agent', 'hr_agent_version', 'hr_resume_parse',
          'hr_agent_step_execution', 'hr_agent_task', 'hr_ai_capacity_lease', 'hr_agent_model_selection']


def save(path, content):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as stream:
        stream.write(content)
        stream.flush()
        os.fsync(stream.fileno())


def values(record):
    return tuple(Json(v) if isinstance(v, (dict, list)) else v for v in record.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user,current_schema()')
            assert tuple(cur.fetchone().values()) == ('hr', 'hr'), 'Unexpected database scope'
            cur.execute("set local lock_timeout='10s'")
            cur.execute("set local statement_timeout='30s'")
            cur.execute(sql.SQL('lock table {} in share row exclusive mode').format(sql.SQL(',').join(map(sql.Identifier, TABLES))))

            def rows(table, where='true', params=()):
                cur.execute(sql.SQL('select * from {} where tenant_id=%s and application_id=%s and ').format(sql.Identifier(table)) + sql.SQL(where) + sql.SQL(' order by id'), SCOPE + tuple(params))
                return [dict(row) for row in cur.fetchall()]

            original_models = rows('hr_llm_model')
            keeper = [row for row in original_models if row['id'] == KEEP_ID]
            assert len(keeper) == 1 and keeper[0]['code'] == 'alibailian' and keeper[0]['name'] == '阿里百炼' and keeper[0]['status'] == 'enabled'
            targets = [row for row in original_models if row['id'] != KEEP_ID]
            if not targets:
                print(json.dumps({'mode': 'apply' if args.apply else 'check', 'deletedModels': 0, 'remainingModel': '阿里百炼'}, ensure_ascii=False))
                return
            assert {row['id'] for row in targets} == EXPECTED_IDS, 'Model set changed; review before deleting'
            for row in targets:
                assert row['status'] == 'disabled' and row['name'].startswith('合成') and '未用于招聘' in row['name']
                assert re.fullmatch(r'(test_model|test_media|debug_fixture|queue_fixture)_\d+', row['code'])
                assert urlsplit(row['base_url']).hostname == '127.0.0.1' and row['model_name'].startswith('synthetic-')
            mids = [row['id'] for row in targets]
            agents = rows('hr_agent')
            assert all(row['model_id'] not in EXPECTED_IDS and not (set(map(int, row['model_ids'])) & EXPECTED_IDS) for row in agents), 'A current agent is bound to a test model'
            versions = rows('hr_agent_version', 'model_id=any(%s)', (mids,))
            vids = [row['id'] for row in versions]
            assert len(versions) == 12 and all(row['current_version_id'] not in vids for row in agents), 'Published fixture versions changed or are in use'
            for version in rows('hr_agent_version', 'not (model_id=any(%s))', (mids,)):
                assert not any(int(model['id']) in EXPECTED_IDS for model in version['model_snapshots']), 'A retained model pool references fixtures'
            selections = rows('hr_agent_model_selection', 'model_id=any(%s) or agent_version_id=any(%s)', (mids, vids))
            assert not selections, 'A durable model choice needs a separate review'
            parses = rows('hr_resume_parse', 'agent_version_id=any(%s)', (vids,))
            assert len(parses) == 6 and all(row['state'] == 'needs_review' for row in parses)
            candidate_ids = list({row['candidate_id'] for row in parses})
            cur.execute("select id,name,status from hr_candidate where tenant_id=%s and application_id=%s and id=any(%s)", SCOPE + (candidate_ids,))
            candidates = [dict(row) for row in cur.fetchall()]
            assert len(candidates) == len(candidate_ids) and all(row['name'] == '合成解析测试' and row['status'] == 'test_archived' for row in candidates), 'Parse belongs to an ordinary candidate'
            asset_ids = [row['asset_id'] for row in parses]
            cur.execute("select id,status from hr_asset where tenant_id=%s and application_id=%s and id=any(%s)", SCOPE + (asset_ids,))
            assert all(row['status'] == 'test_archived' for row in cur.fetchall()), 'A fixture asset is not archived'
            detached_calls = rows('hr_agent_step_execution', 'agent_version_id=any(%s)', (vids,))
            assert len(detached_calls) == 6 and all(row['source_type'] == 'candidate_resume' and row['source_id'] in {p['id'] for p in parses} and row['parent_execution_id'] is None and row['state'] == 'succeeded' for row in detached_calls)
            tasks = rows('hr_agent_task', 'model_id=any(%s)', (mids,))
            assert len(tasks) == 3 and all(row['state'] == 'completed' and row['preview'] for row in tasks), 'A test-model queue task is active or used for business'
            tids = [row['id'] for row in tasks]
            task_calls = rows('hr_agent_step_execution', 'id=any(%s)', ([row['call_id'] for row in tasks],))
            assert len(task_calls) == len(tasks) and all(row['source_type'] == 'agent_debug' and row['state'] == 'succeeded' and row['parent_execution_id'] is None for row in task_calls)
            cur.execute('select count(*) from hr_agent_task where retry_of=any(%s) and not (id=any(%s))', (tids, tids))
            assert cur.fetchone()['count'] == 0, 'A retained task retries a fixture task'
            leases = rows('hr_ai_capacity_lease', 'model_id=any(%s) or task_id=any(%s)', (mids, tids))
            assert len(leases) == 4 and all(row['state'] == 'completed' for row in leases)
            retained_versions = rows('hr_agent_version', 'not (id=any(%s))', (vids,))
            retained_tasks = rows('hr_agent_task', 'not (id=any(%s))', (tids,))
            counts = {'models': len(targets), 'syntheticVersions': len(versions), 'completedDebugTasks': len(tasks), 'completedCapacityLeases': len(leases), 'retainedParseResults': len(parses), 'retainedCallRecords': len(detached_calls) + len(task_calls)}
            if not args.apply:
                db.rollback()
                print(json.dumps({'mode': 'check', 'cleanup': counts, 'remainingModel': '阿里百炼', 'currentAgentsUnchanged': True}, ensure_ascii=False))
                return

            stamp = datetime.datetime.now(ZoneInfo('Asia/Shanghai')).strftime('%Y%m%d-%H%M%S')
            directory = ROOT / '.local' / ('test-model-cleanup-' + stamp)
            directory.mkdir(mode=0o700)
            deleted = {'hr_llm_model': targets, 'hr_agent_version': versions, 'hr_agent_task': tasks, 'hr_ai_capacity_lease': leases}
            changed = {'hr_resume_parse': parses, 'hr_agent_step_execution': detached_calls}
            save(directory / 'backup.json', json.dumps({'scope': SCOPE, 'reason': '用户要求保留阿里百炼并删除其余测试模型', 'deleted': deleted, 'changed': changed, 'retainedModelId': KEEP_ID}, ensure_ascii=False, indent=2, default=str) + '\n')
            restore = ['BEGIN;', "SET LOCAL search_path TO hr;"]
            for table, records in deleted.items():
                for record in records:
                    command = sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, record)), sql.SQL(',').join(sql.Placeholder() for _ in record))
                    restore.append(cur.mogrify(command, values(record)).decode() + ';')
            for table, records in changed.items():
                for record in records:
                    fields = {k: v for k, v in record.items() if k != 'id'}
                    command = sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in fields))
                    restore.append(cur.mogrify(command, values(fields) + (record['id'],)).decode() + ';')
            save(directory / 'restore.sql', '\n'.join(restore + ['COMMIT;', '']))

            cur.execute("update hr_resume_parse set agent_version_id=null where tenant_id=%s and application_id=%s and id=any(%s)", SCOPE + ([row['id'] for row in parses],))
            assert cur.rowcount == len(parses)
            # Retain result/call content and its agent/model label after archiving the synthetic version.
            cur.execute("update hr_agent_step_execution s set agent_id=coalesce(s.agent_id,v.agent_id),model_name=coalesce(s.model_name,v.model_snapshot->>'name'),agent_version_id=null from hr_agent_version v where s.tenant_id=%s and s.application_id=%s and s.agent_version_id=v.id and s.id=any(%s)", SCOPE + ([row['id'] for row in detached_calls],))
            assert cur.rowcount == len(detached_calls)
            for table in ('hr_ai_capacity_lease', 'hr_agent_task', 'hr_agent_version', 'hr_llm_model'):
                ids = [row['id'] for row in deleted[table]]
                cur.execute(sql.SQL('delete from {} where tenant_id=%s and application_id=%s and id=any(%s)').format(sql.Identifier(table)), SCOPE + (ids,))
                assert cur.rowcount == len(ids), 'Concurrent change during cleanup'
            assert rows('hr_llm_model') == keeper, 'Ali Bailian configuration changed'
            assert rows('hr_agent') == agents, 'Current agent bindings or versions changed'
            assert rows('hr_agent_version') == retained_versions, 'Retained published versions changed'
            assert rows('hr_agent_task') == retained_tasks, 'Ali Bailian queue records changed'
            assert rows('hr_agent_step_execution', 'id=any(%s)', ([row['id'] for row in task_calls],)) == task_calls, 'Debug history changed'
            for row in parses:
                assert rows('hr_resume_parse', 'id=%s', (row['id'],)) == [{**row, 'agent_version_id': None}], 'Parse result content changed'
            print(json.dumps({'mode': 'apply', 'cleanup': counts, 'remainingModel': '阿里百炼', 'currentAgentsUnchanged': True, 'backup': str(directory)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
