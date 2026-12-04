"""Preview/initialize precise interviewer job scopes once; retain all legacy category data."""
import argparse
import datetime
import json
import time
from contextlib import closing

from psycopg2 import sql
from tools.migrations.init_platform import ROOT, CONFIG, connect

BUTTON = 'configureInterviewers'
SCOPE = 'hr-interviewer-job-v1'


def initialize_scopes(cur, apply=False, tenant='zz'):
    """The caller owns a transaction and a trusted, already selected schema."""
    scope = (tenant, 'hr')
    if apply:
        # Freeze only the migration inputs for this short transaction. NOWAIT avoids
        # deadlocking an old scheduler that already holds an application row.
        for area in ('categories', 'interviewers'):
            cur.execute("select pg_try_advisory_xact_lock(hashtext(%s))", (f'hr:{tenant}:{area}',))
            if not cur.fetchone()[0]:
                raise RuntimeError('Configuration is being edited; retry migration after it finishes')
        cur.execute('lock table hr_job,hr_job_category,hr_interviewer,hr_interviewer_category,hr_application in share row exclusive mode nowait')
        ddl = (ROOT / 'src/main/resources/db/interviewer_schema.sql').read_text()
        cur.execute(ddl[ddl.index('-- Job scopes belong'):])
    cur.execute("select to_regclass('hr_interviewer_job') is not null and to_regclass('hr_interviewer_job_migration') is not null")
    ready = cur.fetchone()[0]
    initialized = False
    if ready:
        cur.execute('select id from hr_interviewer_job_migration where tenant_id=%s and application_id=%s', scope)
        initialized = cur.fetchone() is not None
    cur.execute("""select distinct ic.interviewer_id,j.id,ic.category_id
        from hr_interviewer_category ic
        join hr_job j on j.tenant_id=ic.tenant_id and j.application_id=ic.application_id
        join hr_job_category c on c.tenant_id=j.tenant_id and c.application_id=j.application_id and c.id=j.category_id
        left join hr_job_category p on p.tenant_id=c.tenant_id and p.application_id=c.application_id and p.id=c.parent_id
        where ic.tenant_id=%s and ic.application_id=%s and ic.enabled=true and j.archived=false
          and (ic.category_id=c.id or ic.category_id=c.parent_id)
          and c.status='enabled' and (c.parent_id is null or p.status='enabled')
        order by ic.interviewer_id,j.id,ic.category_id""", scope)
    source = cur.fetchall()
    pairs = sorted({(person, job) for person, job, _ in source})
    existing = set()
    if ready:
        cur.execute('select interviewer_id,job_id from hr_interviewer_job where tenant_id=%s and application_id=%s', scope)
        existing = set(cur.fetchall())  # Includes disabled rows: never resurrect a deliberate removal.
    pending = [] if initialized else [pair for pair in pairs if pair not in existing]
    cur.execute("""select distinct ic.interviewer_id,ic.category_id from hr_interviewer_category ic
        where ic.tenant_id=%s and ic.application_id=%s and ic.enabled=true order by ic.interviewer_id,ic.category_id""", scope)
    unmatched = [list(row) for row in cur.fetchall() if row not in {(person, category) for person, _, category in source}]
    cur.execute("""select a.id,a.job_id,a.snapshot#>>'{job,categoryId}',j.category_id
        from hr_application a join hr_job j on j.id=a.job_id and j.tenant_id=a.tenant_id and j.application_id=a.application_id
        where a.tenant_id=%s and a.application_id=%s and a.archived=false
        and a.state not in ('closed','withdrawn','hired','not_hired')
        and (a.snapshot#>>'{job,categoryId}') is distinct from j.category_id::text order by a.id""", scope)
    differences = [list(row) for row in cur.fetchall()]
    if apply and differences and not initialized:
        raise RuntimeError('Active application snapshot categories differ from current jobs; review preview and reconcile before applying')
    inserted = []
    if apply and not initialized:
        base = int(time.time() * 1000) * 1000000
        for index, (person, job) in enumerate(pending):
            identity = base + index + 1
            cur.execute("""insert into hr_interviewer_job
                (id,tenant_id,application_id,interviewer_id,job_id,enabled,founder,founder_name,found_time,updater,updater_name,update_time,actor_type)
                values(%s,%s,%s,%s,%s,true,0,'职位范围迁移',now(),0,'职位范围迁移',now(),'system')""", (identity, *scope, person, job))
            inserted.append({'id': str(identity), 'interviewerId': str(person), 'jobId': str(job)})
        # Invalidate editors opened before migration. Job content/publication revisions stay untouched.
        for person in sorted({person for person, _ in pending}):
            cur.execute('update hr_interviewer set revision=revision+1 where tenant_id=%s and application_id=%s and id=%s', (*scope, person))
        for job in sorted({job for _, job in pending}):
            cur.execute('update hr_job set interviewer_revision=interviewer_revision+1 where tenant_id=%s and application_id=%s and id=%s', (*scope, job))
        cur.execute("""insert into hr_interviewer_job_migration
            (id,tenant_id,application_id,manifest,founder,founder_name,found_time,updater,updater_name,update_time,actor_type)
            values(%s,%s,%s,%s::jsonb,0,'职位范围迁移',now(),0,'职位范围迁移',now(),'system')""", (base + len(pending) + 1, *scope, json.dumps(inserted)))
    return {'schemaReady': ready, 'alreadyInitialized': initialized, 'pendingCount': len(pending),
            'source': [[str(value) for value in row] for row in source],
            'unmatchedCategories': [[str(value) for value in row] for row in unmatched],
            'snapshotDifferences': [[str(value) if value is not None else None for value in row] for row in differences],
            'inserted': inserted, 'legacyDataRetained': True}


def metadata(cur, apply=False):
    if apply:
        cur.execute("select pg_advisory_xact_lock(hashtext(%s))", (SCOPE + '-metadata',))
    changes = []
    base = int(time.time() * 1000) * 1000000

    def ensure(table, row, keys):
        cur.execute(sql.SQL('select {} from {} where {}').format(
            sql.SQL(',').join(map(sql.Identifier, row)), sql.Identifier(table),
            sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(key)) for key in keys)), [row[key] for key in keys])
        rows = cur.fetchall()
        if len(rows) > 1:
            raise RuntimeError('Duplicate metadata: ' + table)
        if rows:
            if list(rows[0]) != list(row.values()):
                raise RuntimeError('Existing metadata differs: ' + table + '; inspect before applying')
            return
        changes.append({'table': table, 'row': {'id': base + len(changes) + 1, **row}})

    ensure('zz_button', {'application_id': 'hr', 'button_id': BUTTON, 'button_name': '配置面试官',
           'button_label': '配置面试官', 'button_event': BUTTON, 'button_icon': 'User', 'button_type': 'primary', 'button_idx': 320},
           ['application_id', 'button_id'])
    ensure('zz_menu_button', {'application_id': 'hr', 'menu_id': 'jobList', 'button_id': BUTTON,
           'label': '配置面试官', 'event': BUTTON, 'type': 'primary', 'seq': 35, 'display_position': 2,
           'open_type': 0, 'op': 0, 'no_auth': 0, 'link': 1, 'text': 1}, ['application_id', 'menu_id', 'button_id'])
    ensure('zz_tenant_menu_button', {'tenant_id': 'zz', 'application_id': 'hr', 'client': 'qw',
           'menu_id': 'jobList', 'button_id': BUTTON}, ['tenant_id', 'application_id', 'client', 'menu_id', 'button_id'])
    # Extend only roles already authorized to both list and save jobs. No employee role changes.
    cur.execute("""select p.role_id from zz_permission p join zz_tenant_role r
        on r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.role_id=p.role_id and r.status=1
        where p.tenant_id='zz' and p.application_id='hr' and p.menu_id='jobList' and p.button_id in ('search','save')
        group by p.role_id having count(distinct p.button_id)=2 order by p.role_id""")
    for (role,) in cur.fetchall():
        ensure('zz_permission', {'tenant_id': 'zz', 'application_id': 'hr', 'role_id': role,
               'menu_id': 'jobList', 'button_id': BUTTON}, ['tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id'])
    snapshot = None
    if apply and changes:
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        snapshot = ROOT / f'.local/interviewer-job-metadata-{stamp}.json'
        snapshot.parent.mkdir(exist_ok=True)
        with snapshot.open('x', encoding='utf-8') as stream:
            snapshot.chmod(0o600)
            json.dump({'scope': SCOPE, 'changes': changes}, stream, ensure_ascii=False, indent=2)
        for change in changes:
            row = change['row']
            cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(change['table']),
                sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
    return {'changes': changes if not apply else len(changes), 'snapshot': str(snapshot) if snapshot else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    # Explicit identity checks and read-only defaults; no output includes connection configuration.
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected business database identity')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='60s'")
            business = initialize_scopes(cur, args.apply)
    with closing(connect(CONFIG['anyline']['datasource'])) as db, db:
        with db.cursor() as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"]):
                raise RuntimeError('Unexpected platform database identity')
            platform = metadata(cur, args.apply)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'business': business, 'platform': platform,
                      'employeeRolesChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
