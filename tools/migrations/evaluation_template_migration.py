"""Add the interview form without rewriting historical evaluations or results."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            cur.execute("set local lock_timeout='10s'")
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-evaluation-template',))
            def fingerprint():
                cur.execute("select count(*),md5(coalesce(string_agg(row_to_json(e)::text,',' order by id),'')) from (select id,score,recommendation,content,state,revision,submitted_at from hr_evaluation) e")
                evaluations = cur.fetchone()
                cur.execute("select count(*),md5(coalesce(string_agg(row_to_json(r)::text,',' order by id),'')) from hr_interview_result r")
                return evaluations, cur.fetchone()
            before = fingerprint()
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/evaluation_template_schema.sql').read_text())
            cur.execute("select count(*) from information_schema.columns where table_schema=current_user and table_name='hr_evaluation' and column_name='evaluation_details'")
            column = cur.fetchone()[0] == 1
            assert fingerprint() == before, 'Historical evaluation values changed'
            if args.apply:
                assert column
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'detailsColumn': column, 'historicalValuesUnchanged': True}))


if __name__ == '__main__':
    main()
