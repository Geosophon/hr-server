"""Add optional interviewer round preferences; existing records remain unrestricted."""
import argparse
import json
from contextlib import closing
from tools.migrations.init_platform import CONFIG, connect

DDL = """
ALTER TABLE hr_interviewer ADD COLUMN IF NOT EXISTS included_rounds jsonb NOT NULL DEFAULT '[]'::jsonb CHECK(jsonb_typeof(included_rounds)='array');
ALTER TABLE hr_interviewer ADD COLUMN IF NOT EXISTS excluded_rounds jsonb NOT NULL DEFAULT '[]'::jsonb CHECK(jsonb_typeof(excluded_rounds)='array');
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            if cur.fetchone() != ('hr', 'hr'):
                raise RuntimeError('Unexpected HR database identity')
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-interviewer-schema',))
            cur.execute("select column_name from information_schema.columns where table_schema='hr' and table_name='hr_interviewer' and column_name in ('included_rounds','excluded_rounds')")
            existing = {row[0] for row in cur.fetchall()}
            if args.apply:
                cur.execute(DDL)
            print(json.dumps({'mode': 'apply' if args.apply else 'check', 'addedColumns' if args.apply else 'missingColumns': sorted({'included_rounds', 'excluded_rounds'} - existing)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
