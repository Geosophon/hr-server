"""Recoverably clear explicitly synthetic applications in zz/hr only.

Requires both a known test job marker and a synthetic candidate marker.
Related evidence and recruiting history are retained. --rollback is conflict checked.
"""
import argparse
import json
import re
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

BACKUP = ROOT / '.local/test-applications-archive.json'
TEST_CODE = re.compile(r'^(HR_UI_TEST_|HR_IT_|HR_PHASE_IT_|CAT_JOB_|PROP_|MANUAL_|COMP_)')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    assert not (args.apply and args.rollback)
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-test-applications-archive'))")
            if args.rollback:
                saved = json.loads(BACKUP.read_text())
                for row in saved['applications']:
                    cur.execute("select archived,revision from hr_application where id=%s and tenant_id='zz' and application_id='hr' for update", (row['id'],))
                    actual = cur.fetchone()
                    assert actual and actual['archived'] and actual['revision'] == row['revision'] + 1, 'Application changed after cleanup'
                for row in saved['applications']:
                    cur.execute("update hr_application set archived=%s,revision=%s where id=%s and tenant_id='zz' and application_id='hr'", (row['archived'], row['revision'], row['id']))
                print(json.dumps({'restoredApplications': len(saved['applications'])}))
                return
            if args.apply:
                assert not BACKUP.exists(), 'Do not overwrite existing backup'
                cur.execute('alter table hr_application add column if not exists archived boolean not null default false')
            cur.execute("select a.*,j.job_code,j.title as job_title,j.archived as job_archived,c.name as candidate_name from hr_application a join hr_job j on j.id=a.job_id and j.tenant_id=a.tenant_id and j.application_id=a.application_id join hr_candidate c on c.id=a.candidate_id and c.tenant_id=a.tenant_id and c.application_id=a.application_id where a.tenant_id='zz' and a.application_id='hr' order by a.id for update of a")
            rows = [dict(row) for row in cur.fetchall()]
            selected = []
            for row in rows:
                name = row['snapshot'].get('profile', {}).get('name', '') or row['candidate_name'] or ''
                if (TEST_CODE.match(row['job_code']) and row['job_archived']
                        and ('合成' in row['job_title'] or '测试' in row['job_title'])
                        and ('合成' in name or '非真人' in name) and not row.get('archived', False)):
                    assert row['state'] in ('closed', 'withdrawn', 'hired', 'not_hired'), 'Active application requires review'
                    selected.append(row | {'archived': row.get('archived', False)})
            if args.apply:
                BACKUP.write_text(json.dumps({'applications': selected}, ensure_ascii=False, indent=2, default=str) + '\n')
                BACKUP.chmod(0o600)
                cur.execute("update hr_application set archived=true,revision=revision+1 where id=any(%s) and tenant_id='zz' and application_id='hr' and archived=false", ([row['id'] for row in selected],))
                assert cur.rowcount == len(selected)
                cur.execute("select count(*) as n from hr_application where tenant_id='zz' and application_id='hr' and archived=false")
                remaining = cur.fetchone()['n']
            else:
                remaining = len(rows) - len(selected)
            print(json.dumps({'mode': 'apply' if args.apply else 'check', 'syntheticApplicationsCleared': len(selected), 'remainingApplications': remaining, 'relatedHistoryPreserved': True}))


if __name__ == '__main__':
    main()
