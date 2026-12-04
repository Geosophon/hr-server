"""Repair the invitation task discriminator; preserve the old view and all business rows."""
import argparse
import datetime
import json
from psycopg2 import sql
from tools.migrations.init_platform import ROOT, CONFIG, connect

VIEW = 'hr_interview_task_schedule'
BACKUP_VIEW = 'hr_interview_task_schedule_before_invitation_fix'
TABLES = ('hr_appointment', 'hr_appointment_participant', 'hr_interview_participant_invitation', 'hr_notification_task')


def fingerprints(cur):
    result = {}
    for table in TABLES:
        cur.execute(sql.SQL("select count(*),md5(coalesce(string_agg(md5(row_to_json(t)::text),'' order by id),'')) from {} t").format(sql.Identifier(table)))
        result[table] = cur.fetchone()
    return result


def missing_tasks(cur):
    cur.execute("""select count(*) from hr_interview_participant_invitation v
        join hr_appointment a on a.id=v.appointment_id and a.tenant_id=v.tenant_id and a.application_id=v.application_id
        left join hr_interview_task_schedule t on t.id=v.id and t.tenant_id=v.tenant_id and t.application_id=v.application_id
          and t.record_kind='participant_invitation'
        where v.state<>'accepted' and t.id is null""")
    return cur.fetchone()[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('set transaction isolation level repeatable read')
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-interview-participants'))")
            cur.execute("select character_maximum_length from information_schema.columns where table_schema=current_user and table_name=%s and column_name='record_kind'", (VIEW,))
            width = cur.fetchone()[0]
            before_missing = missing_tasks(cur)
            result = {'mode': 'apply' if args.apply else 'check', 'beforeWidth': width, 'missingInvitationTasks': before_missing, 'changed': False}
            if width == 32 and before_missing == 0:
                print(json.dumps(result)); return
            if width != 20:
                raise RuntimeError('Unexpected view column width')
            if args.apply:
                cur.execute("select c.relacl is null,pg_get_userbyid(c.relowner)=current_user,pg_get_viewdef(c.oid,true) from pg_class c where c.oid=%s::regclass", (VIEW,))
                no_grants, owned, definition = cur.fetchone()
                cur.execute("select count(*) from pg_depend d join pg_rewrite r on r.oid=d.objid where d.classid='pg_rewrite'::regclass and d.refobjid=%s::regclass and r.ev_class<>d.refobjid", (VIEW,))
                if not no_grants or not owned or cur.fetchone()[0]:
                    raise RuntimeError('View grants/ownership/dependencies changed; review required')
                cur.execute('select to_regclass(%s)', (BACKUP_VIEW,))
                if cur.fetchone()[0] is not None:
                    raise RuntimeError('Backup view already exists')
                before = fingerprints(cur)
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/interview-invitation-view-{stamp}.json'
                backup.parent.mkdir(exist_ok=True)
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'originalView': VIEW, 'backupView': BACKUP_VIEW, 'definition': definition, 'fingerprints': before}, stream)
                # Rename instead of dropping: the original definition remains available for rollback.
                cur.execute(sql.SQL('alter view {} rename to {}').format(sql.Identifier(VIEW), sql.Identifier(BACKUP_VIEW)))
                source = (ROOT / 'src/main/resources/db/interview_participants_schema.sql').read_text()
                view_sql = 'CREATE VIEW ' + source.split('CREATE OR REPLACE VIEW ', 1)[1]
                cur.execute(view_sql)
                if fingerprints(cur) != before or missing_tasks(cur) != 0:
                    raise RuntimeError('Post-fix consistency check failed; rolling back')
                result.update(changed=True, afterWidth=32, missingInvitationTasksAfter=0, businessRowsUnchanged=True, backup=str(backup))
            print(json.dumps(result))


if __name__ == '__main__':
    main()
