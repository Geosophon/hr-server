"""Prepare interview questions and a read-only recruitment bank. Default: read-only preview."""
import argparse
import datetime
import json
import time
from contextlib import closing
from pathlib import Path

SCOPE = 'hr interview questions v1'
TABLES = ['hr_interview_question_' + name for name in ('workspace', 'draft', 'bank', 'revision', 'batch')]
BUTTONS = [('interviewTaskList', 'questions', '面试题目', 2),
           ('interviewQuestionBank', 'search', '查询', 1),
           ('interviewQuestionBank', 'detail', '查看详情', 2)]


def proposed_grants(permissions):
    """Extend the exact existing capabilities, without assigning people to roles."""
    roles = {}
    for row in permissions:
        roles.setdefault(row['role_id'], set()).add((row['menu_id'], row['button_id']))
    result = []
    for role, buttons in sorted(roles.items()):
        if ('interviewTaskList', 'detail') in buttons:
            result.append((role, 'interviewTaskList', 'questions'))
        if {('applicationList', 'search'), ('applicationList', 'detail')} <= buttons:
            result += [(role, 'interviewQuestionBank', button) for button in ('search', 'detail')]
    return result


def metadata():
    """Only navigation and button availability; Dataset relationships live in YAML."""
    rows = [('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': 'interviewQuestionBank',
             'menu_name': '面试题库', 'menu_icon': 'Collection', 'parent_menu_id': 'recruitment',
             'menu_tree': 'recruitment/interviewQuestionBank', 'menu_seq': 70,
             'router_name': 'hr_interviewQuestionBank', 'router_path': '/recruitment/interview-question-bank',
             'component': 'recruitment/InterviewQuestionBank', 'busi_mode': 0, 'is_hidden': 0},
             ['application_id', 'client', 'menu_id'])]
    for index, (menu, button, label, position) in enumerate(BUTTONS):
        rows.append(('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button,
                     'label': label, 'event': button, 'type': 'primary', 'seq': 400 + index,
                     'display_position': position, 'open_type': 0, 'op': 0, 'no_auth': 0,
                     'link': int(position == 2), 'text': int(position == 2)},
                     ['application_id', 'menu_id', 'button_id']))
        rows.append(('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
                     'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id']))
    return rows


def main():
    from psycopg2 import sql
    from psycopg2.extras import RealDictCursor
    from tools.migrations.init_platform import ROOT, CONFIG, connect
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply', action='store_true')
    mode.add_argument('--rollback', metavar='METADATA_SNAPSHOT')
    parser.add_argument('--grant-existing-roles', action='store_true', help='Explicitly apply previewed capability inheritance; never assign employee roles')
    args = parser.parse_args()
    missing = []
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            for table in TABLES:
                cur.execute('select to_regclass(%s)', [table])
                if cur.fetchone()[0] is None:
                    missing.append(table)
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-question-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/interview_question_schema.sql').read_text())
    changes = []
    snapshot = None
    with closing(connect(CONFIG['anyline']['datasource'])) as db, db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply and not args.rollback:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply or args.rollback:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-question-metadata'))")
            if args.rollback:
                saved = json.loads(Path(args.rollback).read_text())
                if saved.get('scope') != SCOPE:
                    raise RuntimeError('Invalid metadata snapshot')
                for change in reversed(saved['changes']):
                    table, row = change['table'], change['after']
                    if table not in {'zz_menu', 'zz_button', 'zz_menu_button', 'zz_tenant_menu_button', 'zz_permission'} or row.get('application_id') != 'hr':
                        raise RuntimeError('Unexpected rollback table or application')
                    cur.execute(sql.SQL('select * from {} where id=%s for update').format(sql.Identifier(table)), [row['id']])
                    actual = cur.fetchone()
                    if actual is None:
                        continue
                    if any(actual.get(key) != value for key, value in row.items()):
                        raise RuntimeError('Metadata changed; rollback stopped')
                    cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(table)), [row['id']])
                print(json.dumps({'mode': 'rollback', 'businessDataRetained': True, 'permissionsChanged': False}))
                return

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),
                            sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                actual = cur.fetchall()
                if len(actual) > 1:
                    raise RuntimeError('Duplicate metadata: ' + table)
                if actual:
                    if any(actual[0].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Existing metadata differs: ' + table + '; inspect before applying')
                else:
                    changes.append({'table': table, 'after': {'id': int(time.time() * 1000) * 1000000 + len(changes) + 1, **row}})

            for _, button, label, _ in BUTTONS:
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", [button])
                if not cur.fetchone():
                    ensure('zz_button', {'application_id': 'hr', 'button_id': button, 'button_name': label,
                           'button_label': label, 'button_event': button, 'button_icon': 'Collection',
                           'button_type': 'primary', 'button_idx': 400}, ['application_id', 'button_id'])
            for table, row, keys in metadata():
                ensure(table, row, keys)
            cur.execute("select p.role_id,p.menu_id,p.button_id from zz_permission p join zz_tenant_role r on r.role_id=p.role_id and r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.status=1 where p.tenant_id='zz' and p.application_id='hr'")
            grants = proposed_grants(cur.fetchall())
            if args.grant_existing_roles:
                for role, menu, button in grants:
                    ensure('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role,
                           'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                snapshot = ROOT / ('.local/interview-question-metadata-' + stamp + '.json')
                snapshot.parent.mkdir(exist_ok=True)
                with snapshot.open('x') as stream:
                    snapshot.chmod(0o600)
                    json.dump({'scope': SCOPE, 'changes': changes}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']),
                                sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'missingTables': missing,
                      'metadataChanges': len(changes), 'snapshot': str(snapshot) if snapshot else None,
                      'changes': changes if not args.apply else [], 'permissionsChanged': args.apply and args.grant_existing_roles,
                      'proposedGrants': grants, 'employeeRolesChanged': False,
                      'next': 'Grant interviewTaskList/questions and bank search/detail to intended roles after reviewing scope.'}, ensure_ascii=False))


if __name__ == '__main__':
    main()
