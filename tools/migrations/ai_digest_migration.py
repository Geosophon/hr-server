"""Prepare AI digest storage and scoped menu metadata. Default mode is read-only."""
import argparse
import datetime
import json
import time
from contextlib import closing
from psycopg2 import sql
from psycopg2.extras import RealDictCursor, Json
from tools.migrations.init_platform import ROOT, CONFIG, connect

TABLES = ['hr_ai_digest_settings', 'hr_ai_digest_source', 'hr_ai_digest_candidate',
          'hr_ai_digest', 'hr_ai_digest_item', 'hr_ai_digest_recipient']
SOURCES = [
    ('openai', 'https://openai.com/news/rss.xml', 'rss'),
    ('deepmind', 'https://deepmind.google/blog/rss.xml', 'rss'),
    ('google_ai', 'https://blog.google/innovation-and-ai/technology/ai/rss/', 'rss'),
    ('huggingface', 'https://huggingface.co/blog/feed.xml', 'rss'),
    ('transformers', 'https://api.github.com/repos/huggingface/transformers/releases?per_page=30', 'github'),
    ('arxiv', 'https://export.arxiv.org/api/query?search_query=cat%3Acs.AI&start=0&max_results=40&sortBy=submittedDate&sortOrder=descending', 'atom'),
]
BUTTONS = [('search', '查询', 0), ('detail', '查看详情', 2), ('settings', '设置', 1),
           ('recipients', '选择接收人', 0), ('saveSettings', '保存设置', 0), ('sendNow', '立即发送', 0),
           ('collect', '采集并总结', 1), ('progress', '采集进度', 0)]


def metadata():
    rows = []
    for menu, label, path, component, hidden in [
        ('aiDigestList', 'AI前沿快递', '/settings/ai-digests', 'settings/ai-digests/index', 0),
        ('aiDigestView', 'AI前沿快递详情', '/ai-digests/:digestId', 'settings/ai-digests/Detail', 1),
    ]:
        rows.append(('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': menu,
                     'menu_name': label, 'menu_icon': 'Reading', 'parent_menu_id': 'settings',
                     'menu_tree': 'settings/' + menu, 'menu_seq': 80 if not hidden else 81,
                     'router_name': 'hr_' + menu, 'router_path': path, 'component': component,
                     'busi_mode': 0, 'is_hidden': hidden}, ['application_id', 'client', 'menu_id']))
        buttons = [('detail', '查看快递', 0)] if hidden else BUTTONS
        for index, (button, title, position) in enumerate(buttons):
            rows.append(('zz_menu_button', {'application_id': 'hr', 'menu_id': menu,
                         'button_id': button, 'label': title, 'event': button, 'type': 'primary',
                         'seq': 10 + index, 'display_position': position, 'open_type': 0,
                         'op': 0, 'no_auth': 0}, ['application_id', 'menu_id', 'button_id']))
            rows.append(('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr',
                         'client': 'qw', 'menu_id': menu, 'button_id': button},
                         ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id']))
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    next_value = int(time.time() * 1000) * 1000000
    changes = []

    def next_id():
        nonlocal next_value
        next_value += 1
        return next_value

    missing = []
    seeds = []
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        if not args.apply:
            db.set_session(readonly=True)
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("set local time zone 'UTC'")
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': 'hr', 's': 'hr'}:
                raise RuntimeError('Unexpected business identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            for table in TABLES:
                cur.execute('select to_regclass(%s) as name', (table,))
                if cur.fetchone()['name'] is None:
                    missing.append(table)
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-ai-digest-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/ai_digest_schema.sql').read_text())
            if 'hr_ai_digest_source' not in missing or args.apply:
                for code, url, adapter in SOURCES:
                    cur.execute('select id from hr_ai_digest_source where tenant_id=%s and application_id=%s and code=%s', ('zz', 'hr', code))
                    if cur.fetchone():
                        continue
                    seeds.append('source:' + code)
                    if args.apply:
                        cur.execute("insert into hr_ai_digest_source(id,tenant_id,application_id,code,url,adapter,next_poll_at,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values(%s,'zz','hr',%s,%s,%s,current_timestamp,0,'AI快递初始化',current_timestamp,0,'AI快递初始化',current_timestamp,'system')", (next_id(), code, url, adapter))
            else:
                seeds.extend('source:' + code for code, _, _ in SOURCES)
            cur.execute("select id from hr_agent where tenant_id='zz' and application_id='hr' and kind='ai_digest'")
            found = cur.fetchall()
            if len(found) > 1:
                raise RuntimeError('Duplicate digest agents')
            if not found:
                seeds.append('draft:ai_digest')
                cur.execute("select id from hr_llm_model where tenant_id='zz' and application_id='hr' and status='enabled' and last_test_state='succeeded' order by id")
                models = cur.fetchall()
                model = models[0]['id'] if len(models) == 1 else None
                if args.apply:
                    cur.execute("insert into hr_agent(id,tenant_id,application_id,code,name,kind,prompt,model_id,model_ids,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values(%s,'zz','hr','ai_digest','AI前沿快递','ai_digest',%s,%s,%s,0,'AI快递初始化',current_timestamp,0,'AI快递初始化',current_timestamp,'system')", (next_id(), '根据候选及分类设置，生成有来源证据的中文AI前沿快递。', model, Json([str(model)] if model else [])))
    with closing(connect(CONFIG['anyline']['datasource'])) as db, db:
        if not args.apply:
            db.set_session(readonly=True)
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform identity')
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-ai-digest-metadata'))")
            cur.execute("select id from zz_menu where application_id='hr' and client='qw' and menu_id='settings'")
            if not cur.fetchone():
                raise RuntimeError('Settings parent missing')

            def ensure(table, values, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), [values[k] for k in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate metadata: ' + table)
                if found:
                    if any(found[0].get(k) != v for k, v in values.items()):
                        raise RuntimeError('Conflicting metadata: ' + table)
                    return
                changes.append({'table': table, 'before': None, 'after': {'id': next_id(), **values}})

            for button, label, _ in BUTTONS:
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", (button,))
                if cur.fetchone():
                    continue
                cur.execute("select * from zz_button where application_id='hr' and button_id='search'")
                template = dict(cur.fetchone())
                template.pop('id')
                template.update(button_id=button, button_name=label, button_label=label, button_event=button)
                ensure('zz_button', template, ['application_id', 'button_id'])
            for table, values, keys in metadata():
                ensure(table, values, keys)
            cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' and role_id='hr_settings' and menu_id='agentList' and button_id='search'")
            template = cur.fetchone()
            if not template:
                raise RuntimeError('Existing settings role permission missing')
            for button, _, _ in BUTTONS:
                values = {k: v for k, v in dict(template).items() if k != 'id'}
                values.update(menu_id='aiDigestList', button_id=button)
                ensure('zz_permission', values, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / '.local' / ('ai-digest-metadata-' + stamp + '.json')
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x') as stream:
                    backup.chmod(0o600)
                    json.dump({'scope': 'hr-ai-digest-v1', 'changes': changes}, stream, ensure_ascii=False, indent=2, default=str)
                for change in changes:
                    values = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, values)), sql.SQL(',').join(sql.Placeholder() for _ in values)), list(values.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'missingTables': missing, 'businessSeeds': seeds, 'metadataChanges': len(changes), 'settingsRoleGrants': sum(x['table'] == 'zz_permission' for x in changes), 'employeeRoleAssignments': 0, 'externalSends': 0, 'agentPublished': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
