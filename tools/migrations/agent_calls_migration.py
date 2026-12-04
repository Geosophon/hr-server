"""Additive call-ledger fields only; preserves existing calls and all platform permissions."""
import argparse,json
from tools.migrations.init_platform import ROOT,CONFIG,connect
parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
with connect(CONFIG['hr.bootstrap']['business']) as db:
 with db.cursor() as cur:
  cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
  cur.execute("select column_name,is_nullable,data_type from information_schema.columns where table_schema='hr' and table_name='hr_agent_step_execution' order by ordinal_position")
  before=cur.fetchall()
  if args.apply:
   backup=ROOT/'.local/agent-calls-schema-before.json'
   if not backup.exists():backup.write_text(json.dumps(before,ensure_ascii=False)+'\n');backup.chmod(0o600)
   statement=(ROOT/'src/main/resources/db/ai_schema.sql').read_text().split('-- One shared call ledger')[1].split('\n',1)[1]
   cur.execute(statement)
  cur.execute("select count(*) from hr_agent_step_execution");print(json.dumps({'mode':'apply' if args.apply else 'check','existingCalls':cur.fetchone()[0]}))
