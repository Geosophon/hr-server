"""Non-destructive identity schema preparation; no WeChat credentials or users are created."""
import argparse,json
from tools.migrations.init_platform import ROOT,CONFIG,connect
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-wechat-identity-schema',))
   cur.execute("select is_nullable from information_schema.columns where table_schema='hr' and table_name='hr_candidate' and column_name='phone'");before=cur.fetchone()[0]
   if args.apply:
    snapshot=ROOT/'.local/wechat-identity-schema-before.json'
    if not snapshot.exists():snapshot.write_text(json.dumps({'phoneNullable':before,'rollback':'Preserve identity/state history; do not restore NOT NULL while null phones exist'})+'\n');snapshot.chmod(0o600)
    cur.execute((ROOT/'src/main/resources/db/wechat_identity_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_candidate_identity','hr_wechat_oauth_state') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name");audit=dict(cur.fetchall())
   cur.execute("select is_nullable from information_schema.columns where table_schema='hr' and table_name='hr_candidate' and column_name='phone'");nullable=cur.fetchone()[0]
   cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_candidate_session' and column_name in ('identity_provider','identity_appid')");session=cur.fetchone()[0]
   if args.apply:assert nullable=='YES' and session==2 and audit=={'hr_candidate_identity':7,'hr_wechat_oauth_state':7}
 print(json.dumps({'mode':'apply' if args.apply else 'check','phoneNullable':nullable,'sessionSourceColumns':session,'audit':audit},ensure_ascii=False))
if __name__=='__main__':main()
