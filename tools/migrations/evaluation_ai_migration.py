"""Register evaluation report datasets and an unbound report agent draft; preserve grants and versions."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from tools.migrations.init_platform import ROOT, CONFIG, connect

SNAPSHOT = ROOT / '.local/evaluation-ai-migration.json'
DATASETS = [('schedule', 'interviewTaskList'), ('recruitment', 'evaluationList')]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-evaluation-ai-draft'))")
            cur.execute("select id from hr_agent where tenant_id='zz' and application_id='hr' and kind='report'")
            draft_exists = cur.fetchone() is not None
            if not draft_exists and args.apply:
                now = datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
                cur.execute("insert into hr_agent (id,tenant_id,application_id,code,name,kind,description,prompt,revision,status,version_no,last_test_state,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr','hr_report','报告生成','report','按公司面试评价表生成JSON草稿；请绑定模型并测试发布。','',1,'draft',0,'untested',0,'AI评价初始化',%s,0,'AI评价初始化',%s,'system')", (base, now, now))
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-evaluation-ai-metadata'))")
            def ensure(table, row, keys):
                cur.execute(sql.SQL('select id from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                if cur.fetchone():
                    return
                if args.apply:
                    entry = {'id': base + len(changes) + 1, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, entry)), sql.SQL(',').join(sql.Placeholder() for _ in entry)), list(entry.values()))
                    changes.append({'table': table, 'after': entry})
                else:
                    changes.append({'table': table, 'keys': {key: row[key] for key in keys}})
            for model, menu in DATASETS:
                ensure('zz_dataset', {'application_id': 'hr', 'model_id': model, 'dataset_id': 'generateEvaluation', 'dataset_type': 'bean', 'dataset_desc': '面试评价AI生成及结果查询'}, ['application_id', 'model_id', 'dataset_id'])
                ensure('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': menu, 'button_id': 'detail', 'model_id': model, 'dataset_id': 'generateEvaluation'}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id'])
            if args.apply and changes:
                old = json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
                SNAPSHOT.parent.mkdir(exist_ok=True)
                SNAPSHOT.write_text(json.dumps({'changes': old + changes, 'scope': 'Only additive metadata; no grants, bindings or published versions changed'}, ensure_ascii=False, indent=2) + '\n')
                SNAPSHOT.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'metadataChanges': len(changes), 'newReportDraft': not draft_exists, 'bindingsChanged': False, 'grantsChanged': False, 'publishedVersionsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
