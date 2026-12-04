"""Import the user-approved campus JD and recoverably archive synthetic jobs.

Run with --apply after generating .local/campus2026-import/jobs.json.
--rollback archives untouched imported drafts and restores previous job visibility.
No candidate, application, published version or interview history is deleted.
"""
import argparse
import json
import re
import time
from pathlib import Path

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

DIRECTORY = ROOT / '.local/campus2026-import'
BACKUP = DIRECTORY / 'backup.json'
TEST_CODE = re.compile(r'^(HR_UI_TEST_|HR_IT_|HR_PHASE_IT_|CAT_JOB_|PROP_|MANUAL_|COMP_)')


def snake(value):
    return re.sub(r'[A-Z]', lambda m: '_' + m[0].lower(), value)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    assert not (args.apply and args.rollback)
    source = json.loads((DIRECTORY / 'jobs.json').read_text())
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': 'hr', 's': 'hr'}
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-campus2026-import'))")
            if args.rollback:
                saved = json.loads(BACKUP.read_text())
                for job_id in saved['createdIds']:
                    cur.execute("select revision,status from hr_job where id=%s and tenant_id='zz' and application_id='hr' for update", (job_id,))
                    row = cur.fetchone()
                    assert row and row['revision'] == 1 and row['status'] == 'draft', 'Imported job changed; manual rollback required'
                cur.execute("update hr_job set archived=true where id=any(%s) and tenant_id='zz' and application_id='hr'", (saved['createdIds'],))
                for row in saved['beforeJobs']:
                    cur.execute("update hr_job set archived=%s where id=%s and tenant_id='zz' and application_id='hr'", (row['archived'], row['id']))
                print(json.dumps({'restored': len(saved['beforeJobs']), 'importedDraftsArchived': len(saved['createdIds'])}))
                return
            cur.execute("select * from hr_job where tenant_id='zz' and application_id='hr' order by id for update")
            existing = [dict(row) for row in cur.fetchall()]
            tests = [row for row in existing if TEST_CODE.match(row['job_code']) and ('测试' in row['title'] or '合成' in row['title'])]
            assert all(row['status'] == 'closed' for row in tests), 'Active synthetic job requires review'
            assert not any(row['job_code'].startswith('CAMPUS2026_') for row in existing), 'Import already exists; do not duplicate'
            assert len(source['jobs']) == 10
            for job in source['jobs']:
                assert job['headcount'] is None or 1 <= job['headcount'] <= 9999
                assert len(job['responsibilities']) <= 10000 and len(job['requirements']) <= 10000
                assert job['responsibilities'] and job['requirements']
                assert job['targetType'] in ('any', 'campus', 'social')
                assert job['education'] in ('any', 'secondary', 'college', 'bachelor', 'master', 'doctor')
                if job['categoryId']:
                    cur.execute("select name from hr_job_category where id=%s and tenant_id='zz' and application_id='hr' and status='enabled'", (int(job['categoryId']),))
                    assert cur.fetchone()['name'] == job['categoryName']
            if not args.apply:
                print(json.dumps({'syntheticJobsToArchive': len(tests), 'jobsToImport': len(source['jobs']), 'historyPreserved': True}))
                return
            assert not BACKUP.exists(), 'Preserve prior backup; do not overwrite'
            cur.execute('alter table hr_job alter column headcount drop not null')
            cur.execute('alter table hr_job add column if not exists archived boolean not null default false')
            base = int(time.time() * 1000) * 1000000
            created = []
            saved = {'sourceSha256': source['sha256'], 'beforeJobs': [row | {'archived': row.get('archived', False)} for row in tests], 'createdIds': []}
            for index, job in enumerate(source['jobs'], 1):
                row = {snake(key): value for key, value in job.items()}
                row['department_id'] = int(row['department_id'])
                if row['category_id']:
                    row['category_id'] = int(row['category_id'])
                row.update(id=base + index, tenant_id='zz', application_id='hr', status='draft', archived=False,
                           revision=1, version_no=0, founder=1, founder_name='超管', updater=1, updater_name='超管')
                cur.execute(sql.SQL('insert into hr_job ({},found_time,update_time) values ({},localtimestamp,localtimestamp)').format(
                    sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
                created.append(row['id'])
            cur.execute("update hr_job set archived=true where tenant_id='zz' and application_id='hr' and id=any(%s)", ([row['id'] for row in tests],))
            saved['createdIds'] = created
            BACKUP.write_text(json.dumps(saved, ensure_ascii=False, indent=2, default=str) + '\n')
            BACKUP.chmod(0o600)
            cur.execute("select count(*) as n from hr_job where tenant_id='zz' and application_id='hr' and archived=false")
            visible = cur.fetchone()['n']
            assert visible == len(existing) - len(tests) + 10
            print(json.dumps({'syntheticJobsArchived': len(tests), 'jobsImported': len(created), 'visibleJobs': visible, 'historyPreserved': True, 'state': 'draft'}))


if __name__ == '__main__':
    main()
