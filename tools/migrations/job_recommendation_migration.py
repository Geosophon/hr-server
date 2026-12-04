"""Add the job recommendation draft and application actions, inheriting existing audit role permissions."""
import argparse
import datetime
import json
import time
from psycopg2 import sql
from tools.migrations.init_platform import CONFIG, connect


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    base = int(time.time() * 1000) * 1000000
    seeded = False
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-job-recommendation'))")
            cur.execute("select id from hr_agent where tenant_id='zz' and application_id='hr' and kind='recommend'")
            seeded = not bool(cur.fetchone())
            if args.apply and seeded:
                now = datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
                cur.execute("insert into hr_agent (id,tenant_id,application_id,code,name,kind,description,prompt,revision,status,version_no,last_test_state,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr','hr_recommend','职位推荐','recommend','比较多个职位与简历，按匹配程度排序，供初筛人工审核参考；请绑定模型后发布。','',1,'draft',0,'untested',0,'职位推荐初始化',%s,0,'职位推荐初始化',%s,'system')", (base, now, now))
    pending = []
    rows = [
        ('zz_dataset', {'application_id': 'hr', 'model_id': 'recruitment', 'dataset_id': 'recommendJobs', 'dataset_type': 'bean', 'dataset_desc': '初筛复核时按简历推荐多个职位'}, ['application_id', 'model_id', 'dataset_id']),
        ('zz_dataset', {'application_id': 'hr', 'model_id': 'recruitment', 'dataset_id': 'selectRecommendedJob', 'dataset_type': 'bean', 'dataset_desc': '选择推荐岗位并重新初筛'}, ['application_id', 'model_id', 'dataset_id']),
        ('zz_button', {'application_id': 'hr', 'button_id': 'recommend', 'button_name': '职位推荐', 'button_label': '职位推荐', 'button_event': 'recommend', 'button_icon': 'Connection', 'button_type': 'primary', 'button_idx': 40}, ['application_id', 'button_id']),
        ('zz_menu_button', {'application_id': 'hr', 'menu_id': 'applicationList', 'button_id': 'recommend', 'label': '职位推荐', 'event': 'recommend', 'icon': 'Connection', 'type': 'primary', 'seq': 45, 'display_position': 2, 'open_type': 0, 'op': 0, 'no_auth': 0, 'link': 1, 'text': 1}, ['application_id', 'menu_id', 'button_id']),
        ('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw', 'menu_id': 'applicationList', 'button_id': 'recommend'}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id']),
    ]
    for button, dataset in [('audit', 'recommendJobs'), ('recommend', 'recommendJobs'), ('audit', 'selectRecommendedJob'), ('recommend', 'selectRecommendedJob')]:
        rows.append(('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'applicationList', 'button_id': button, 'model_id': 'recruitment', 'dataset_id': dataset}, ['application_id', 'menu_id', 'button_id', 'model_id', 'dataset_id']))
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"])
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-job-recommendation-metadata'))")
            cur.execute("select distinct role_id from zz_permission where tenant_id='zz' and application_id='hr' and menu_id='applicationList' and button_id='audit'")
            for (role,) in cur.fetchall():
                rows.append(('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role, 'menu_id': 'applicationList', 'button_id': 'recommend'}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id']))
            for index, (table, row, keys) in enumerate(rows):
                cur.execute(sql.SQL('select id from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), [row[k] for k in keys])
                existing = cur.fetchall()
                assert len(existing) <= 1, 'Duplicate metadata'
                if existing:
                    continue
                pending.append({'table': table, 'key': {key: row[key] for key in keys}})
                if args.apply:
                    value = {'id': base + index + 1, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, value)), sql.SQL(',').join(sql.Placeholder() for _ in value)), list(value.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'seedDraft': seeded, 'metadataChanges': len(pending), 'personnelAssignmentsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
