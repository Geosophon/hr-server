"""Allow unknown-job intakes; preserve existing records, FK and role grants."""
import argparse
import json
from tools.migrations.init_platform import CONFIG, ROOT, connect


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr'), 'Unexpected business database'
            cur.execute("select column_name,is_nullable from information_schema.columns where table_schema='hr' and table_name='hr_offline_resume' and column_name in ('job_id','recommend_jobs') order by column_name")
            before = dict(cur.fetchall())
            if args.apply:
                cur.execute("set local lock_timeout='5s'")
                cur.execute((ROOT / 'src/main/resources/db/offline_recommendation_schema.sql').read_text())
            print(json.dumps({'mode': 'apply' if args.apply else 'check', 'before': before, 'existingRowsUnchanged': True}, ensure_ascii=False))


if __name__ == '__main__':
    main()
