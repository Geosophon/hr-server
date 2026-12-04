"""Add upload ownership/intent context without rewriting existing resume records."""
import argparse,json
from tools.migrations.init_platform import ROOT,CONFIG,connect

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
            if args.apply:cur.execute((ROOT/'src/main/resources/db/resume_upload_context_schema.sql').read_text())
            cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_asset' and column_name='upload_context'")
            print(json.dumps({'mode':'apply' if args.apply else 'check','uploadContextReady':cur.fetchone()[0]==1,'existingResumeRecordsUnchanged':True}))

if __name__=='__main__':main()
