"""Compatible interview participants schema and narrowly inherited action permissions; read-only by default."""
import argparse
import datetime
import json
import time

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

BUTTONS = [
    ('interviewTaskList', 'transfer', '转交面试', 'confirmSlots'),
    ('interviewTaskList', 'addInterviewers', '添加面试官', 'confirmSlots'),
    ('interviewTaskList', 'respondInvitation', '确认面试邀请', 'confirmSlots'),
    ('interviewTaskList', 'withdrawInvitation', '撤回面试邀请', 'confirmSlots'),
    ('appointmentList', 'confirmTeamConclusion', '确认多人面试结论', 'complete'),
]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-participants'))")
                cur.execute((ROOT / 'src/main/resources/db/interview_participants_schema.sql').read_text())
            cur.execute("select table_name,column_name from information_schema.columns where table_schema=current_user and (table_name in ('hr_interview_participant_invitation','hr_interview_evaluation_summary') or table_name='hr_appointment' and column_name in ('organizer_employee_id','participant_revision','evaluation_roster','evaluation_frozen_at') or table_name='hr_appointment_participant' and column_name='assignment_state' or table_name='hr_calendar_sync' and column_name in ('desired_participant_revision','synced_participant_revision')) order by table_name,column_name")
            columns = [list(row) for row in cur.fetchall()]
            cur.execute("select count(*) from hr_appointment a where a.mode='human' and a.proposal_id is null")
            legacy_without_proposal = cur.fetchone()[0]
    backup = None
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-participants-metadata'))")

            def ensure(table, row, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(
                    sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
                found = cur.fetchall()
                if len(found) > 1:
                    raise RuntimeError('Duplicate metadata: ' + table)
                if found:
                    if any(found[0].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Existing metadata differs; inspect before apply: ' + table)
                    return
                changes.append({'table': table, 'before': None, 'after': {'id': base + len(changes) + 1, **row}})

            for seq, (menu, button, label, source) in enumerate(BUTTONS):
                cur.execute("select id from zz_menu_button where application_id='hr' and menu_id=%s and button_id=%s", [menu, source])
                if not cur.fetchone():
                    raise RuntimeError('Source action not registered: ' + menu + '.' + source)
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", [button])
                if not cur.fetchone():
                    ensure('zz_button', {'application_id': 'hr', 'button_id': button, 'button_name': label,
                           'button_label': label, 'button_event': button, 'button_icon': 'Edit',
                           'button_type': 'primary', 'button_idx': 200 + seq}, ['application_id', 'button_id'])
                ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': menu, 'button_id': button,
                       'label': label, 'event': button, 'type': 'primary', 'seq': 200 + seq,
                       'display_position': 0, 'open_type': 0, 'op': 0, 'no_auth': 0},
                       ['application_id', 'menu_id', 'button_id'])
                ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
                       'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
                # Only roles already permitted both to read this menu and execute the analogous action.
                cur.execute("select distinct p.role_id from zz_permission p join zz_tenant_role r on r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.role_id=p.role_id and r.status=1 where p.tenant_id='zz' and p.application_id='hr' and p.menu_id=%s and p.button_id=%s and exists(select 1 from zz_permission d where d.tenant_id=p.tenant_id and d.application_id=p.application_id and d.role_id=p.role_id and d.menu_id=p.menu_id and d.button_id='detail')", [menu, source])
                for row in cur.fetchall():
                    ensure('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': row['role_id'],
                           'menu_id': menu, 'button_id': button}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/interview-participants-metadata-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'changes': changes, 'scope': ['zz', 'hr']}, stream, ensure_ascii=False, indent=2)
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(
                        sql.Identifier(change['table']), sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'columns': columns,
                      'legacyWithoutProposal': legacy_without_proposal, 'metadataChanges': len(changes),
                      'changes': changes if not args.apply else [], 'snapshot': str(backup) if backup else None,
                      'employeeRolesChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
