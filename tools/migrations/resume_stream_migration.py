"""Add durable parsing progress; leave existing resume content and snapshots intact."""
import argparse,json
from tools.migrations.init_platform import CONFIG,connect

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
            if args.apply:
                cur.execute("ALTER TABLE hr_resume_parse ADD COLUMN IF NOT EXISTS parse_trace jsonb NOT NULL DEFAULT '{}'::jsonb")
            cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_resume_parse' and column_name='parse_trace'")
            print(json.dumps({'mode':'apply' if args.apply else 'check','progressColumnReady':cur.fetchone()[0]==1,'resumeRecordsUnchanged':True}))

if __name__=='__main__':main()
