"""Clear the user-selected historical intake cohort with a recoverable backup.

Newer intakes are excluded by the observed cutoff. Assets, profiles and formal
applications remain intact. Blocked/pending/running parser tasks are cancelled.
"""
import argparse
import json
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

BACKUP = ROOT / '.local/offline-history-cleanup.json'
CUTOFF = '2026-10-13 05:45:58.023580'  # latest record observed when cleanup was requested, UTC


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    assert not (args.apply and args.rollback)
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-offline-history-cleanup'))")
            if args.rollback:
                saved = json.loads(BACKUP.read_text())
                for row in saved['records']:
                    cur.execute("select archived,revision from hr_offline_resume where tenant_id='zz' and application_id='hr' and id=%s for update", (row['id'],))
                    current = cur.fetchone()
                    assert current['archived'] and current['revision'] == row['revision'] + 1, 'Record changed after cleanup'
                for row in saved['parsers']:
                    cur.execute("select state,revision from hr_resume_parse where tenant_id='zz' and application_id='hr' and id=%s for update", (row['id'],))
                    current = cur.fetchone()
                    assert current['state'] == 'cancelled' and current['revision'] == row['revision'] + 1, 'Parser changed after cleanup'
                for row in saved['records']:
                    cur.execute("update hr_offline_resume set archived=%s,state=%s,claim_hash=%s,expires_at=%s,revision=%s where tenant_id='zz' and application_id='hr' and id=%s", (row['archived'], row['state'], row['claim_hash'], row['expires_at'], row['revision'], row['id']))
                for row in saved['parsers']:
                    cur.execute("update hr_resume_parse set state=%s,lease_until=%s,error_code=%s,revision=%s where tenant_id='zz' and application_id='hr' and id=%s", (row['state'], row['lease_until'], row['error_code'], row['revision'], row['id']))
                print(json.dumps({'restoredIntakes': len(saved['records']), 'restoredParserTasks': len(saved['parsers'])}))
                return
            if args.apply:
                assert not BACKUP.exists(), 'Preserve prior backup'
                cur.execute('alter table hr_offline_resume add column if not exists archived boolean not null default false')
                cur.execute("alter table hr_offline_resume add column if not exists file_name varchar(180) not null default ''")
                cur.execute("update hr_offline_resume r set file_name=a.file_name from hr_asset a where r.asset_id=a.id and r.tenant_id=a.tenant_id and r.application_id=a.application_id and r.tenant_id='zz' and r.application_id='hr' and r.file_name=''")
            cur.execute("select * from hr_offline_resume where tenant_id='zz' and application_id='hr' and found_time<=%s order by id for update", (CUTOFF,))
            rows = [dict(r) | {'archived': r.get('archived', False)} for r in cur.fetchall() if not r.get('archived', False)]
            parser_ids = [r['parse_id'] for r in rows if r['parse_id']]
            cur.execute("select * from hr_resume_parse where tenant_id='zz' and application_id='hr' and id=any(%s) and state in ('pending','running','blocked') for update", (parser_ids,))
            parsers = [dict(r) for r in cur.fetchall()]
            if args.apply:
                BACKUP.write_text(json.dumps({'cutoffUtc': CUTOFF, 'records': rows, 'parsers': parsers}, ensure_ascii=False, indent=2, default=str) + '\n')
                BACKUP.chmod(0o600)
                cur.execute("update hr_offline_resume set archived=true,state='closed',claim_hash=null,expires_at=null,revision=revision+1 where tenant_id='zz' and application_id='hr' and id=any(%s)", ([r['id'] for r in rows],))
                assert cur.rowcount == len(rows)
                cur.execute("update hr_resume_parse set state='cancelled',lease_until=null,error_code='OFFLINE_HISTORY_CLEARED',revision=revision+1 where tenant_id='zz' and application_id='hr' and id=any(%s)", ([r['id'] for r in parsers],))
                cur.execute("select count(*) as n from hr_offline_resume where tenant_id='zz' and application_id='hr' and archived=false")
                visible = cur.fetchone()['n']
            else:
                visible = None
            print(json.dumps({'historicalIntakesCleared': len(rows), 'cancelledParserTasks': len(parsers), 'remainingVisibleIntakes': visible, 'newerIntakesPreserved': True, 'privateFilesPreserved': True}))


if __name__ == '__main__':
    main()
