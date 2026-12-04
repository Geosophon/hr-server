"""Add interviewer resume pool and wishes; default is a read-only, exact metadata preview."""
import argparse
import datetime
import json
import time
from contextlib import closing

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

SCOPE = 'hr interview interest v1; no employee role assignments'
POOL_BUTTONS = [('search', '查询', 1), ('detail', '查看简历', 2),
                ('download', '查看原件', 0), ('express', '有意愿面试', 2), ('withdraw', '取消意愿', 2)]
PLAN_BUTTONS = {'search', 'plan', 'applications', 'preview', 'offer'}


def role_buttons(permissions):
    """Only extend existing capabilities, never grant appointment permissions."""
    grants = {}
    for row in permissions:
        grants.setdefault(row['role_id'], set()).add((row['menu_id'], row['button_id']))
    result = []
    for role, buttons in grants.items():
        if {('applicationList', 'search'), ('applicationList', 'detail')} <= buttons:
            result.append((role, 'interests'))
            if {('appointmentList', button) for button in PLAN_BUTTONS} <= buttons:
                result.append((role, 'arrangeInterview'))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--apply', action='store_true')
    group.add_argument('--rollback', metavar='SNAPSHOT')
    args = parser.parse_args()
    changes = []
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-interest-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/interview_interest_schema.sql').read_text())
            cur.execute("select to_regclass('hr_interview_interest') is not null")
            ready = cur.fetchone()[0]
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
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-interest-metadata'))")
            if args.rollback:
                from pathlib import Path
                snapshot = json.loads(Path(args.rollback).read_text())
                if snapshot.get('scope') != SCOPE:
                    raise RuntimeError('Snapshot does not belong to this migration')
                allowed = {'zz_menu', 'zz_button', 'zz_menu_button', 'zz_tenant_menu_button', 'zz_permission'}
                for change in reversed(snapshot['changes']):
                    row, table = change['after'], change['table']
                    if table not in allowed or change['before'] is not None or row.get('application_id') != 'hr':
                        raise RuntimeError('Invalid rollback entry')
                    cur.execute(sql.SQL('select * from {} where id=%s for update').format(sql.Identifier(table)), [row['id']])
                    found = cur.fetchone()
                    if found is None:
                        continue
                    if any(found.get(key) != value for key, value in row.items()):
                        raise RuntimeError('Metadata changed after migration; rollback stopped')
                    cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(table)), [row['id']])
                print(json.dumps({'mode': 'rollback', 'businessDataRetained': True}))
                return

            base = int(time.time() * 1000) * 1000000

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(
                    sql.Identifier(table), sql.SQL(' and ').join(
                        sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate metadata: ' + table)
                if found:
                    # Never overwrite an existing operator configuration.
                    if any(found[0].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Existing metadata differs: ' + table + '; inspect before applying')
                    return
                changes.append({'table': table, 'before': None, 'after': {'id': base + len(changes) + 1, **row}})

            ensure('zz_menu', {'application_id': 'hr', 'client': 'qw', 'menu_id': 'resumePool',
                   'menu_name': '初筛通过简历', 'menu_icon': 'Files', 'parent_menu_id': 'myInterview',
                   'menu_tree': 'myInterview/resumePool', 'menu_seq': 30, 'router_name': 'hr_resumePool',
                   'router_path': '/interviewers/resume-pool', 'component': 'interviewers/ResumePool',
                   'busi_mode': 0, 'is_hidden': 0}, ['application_id', 'client', 'menu_id'])
            for menu, buttons in [('resumePool', POOL_BUTTONS), ('applicationList', [
                    ('interests', '查看意愿', 2), ('arrangeInterview', '安排面试', 2)])]:
                for seq, (button, label, position) in enumerate(buttons):
                    # Existing general button definitions are shared; add only missing ones.
                    cur.execute("select id from zz_button where application_id='hr' and button_id=%s", [button])
                    if not cur.fetchone():
                        ensure('zz_button', {'application_id': 'hr', 'button_id': button, 'button_name': label,
                               'button_label': label, 'button_event': button, 'button_icon': 'Edit',
                               'button_type': 'primary', 'button_idx': 100 + seq}, ['application_id', 'button_id'])
                    ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button,
                           'label': label, 'event': button, 'type': 'primary', 'seq': 300 + seq,
                           'display_position': position, 'open_type': 0, 'op': 0, 'no_auth': 0,
                           'link': int(position == 2), 'text': int(position == 2)},
                           ['application_id', 'menu_id', 'button_id'])
                    ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
                           'menu_id': menu, 'button_id': button},
                           ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
            cur.execute("select role_id from zz_tenant_role where tenant_id='zz' and application_id='hr' and role_id='hr_interviewer' and status=1")
            if not cur.fetchone():
                raise RuntimeError('Active hr_interviewer role is required; no roles will be created')
            grants = [('hr_interviewer', 'resumePool', button) for button, _, _ in POOL_BUTTONS]
            cur.execute("select p.role_id,p.menu_id,p.button_id from zz_permission p join zz_tenant_role r on r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.role_id=p.role_id and r.status=1 where p.tenant_id='zz' and p.application_id='hr'")
            grants += [(role, 'applicationList', button) for role, button in role_buttons(cur.fetchall())]
            for role, menu, button in grants:
                ensure('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role,
                       'menu_id': menu, 'button_id': button},
                       ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            backup = None
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/interview-interest-metadata-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'scope': SCOPE, 'changes': changes}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(
                        sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'tableReady': ready,
                      'metadataChanges': len(changes), 'changes': changes if not args.apply else [],
                      'snapshot': str(backup) if backup else None, 'employeeRolesChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
