"""Cancel only candidate-created screening requests that have never started."""
import argparse,json,time
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect

def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':'hr','s':'hr'}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-manual-screen-switch',))
   cur.execute("select a.id,a.state,a.revision,e.id as execution_id from hr_application a join hr_ai_execution e on e.application_record_id=a.id and e.tenant_id=a.tenant_id and e.application_id=a.application_id where a.tenant_id='zz' and a.application_id='hr' and a.state='screening_manual' and e.kind='screen' and e.actor_type='candidate' and e.state='pending' and e.attempts=0 and not exists(select 1 from hr_ai_execution n where n.tenant_id=e.tenant_id and n.application_id=e.application_id and n.application_record_id=e.application_record_id and n.kind='screen' and (n.found_time>e.found_time or n.found_time=e.found_time and n.id>e.id)) order by a.id for update of a,e")
   rows=[dict(row) for row in cur.fetchall()]
   if args.apply and rows:
    path=ROOT/'.local/manual-screen-switch.json';assert not path.exists(),'A prior migration snapshot exists; inspect before another change'
    path.write_text(json.dumps({'scope':'zz/hr candidate-created unstarted screen tasks only','before':rows},ensure_ascii=False,default=str)+'\n');path.chmod(0o600)
    base=int(time.time()*1000)*1000000
    for index,row in enumerate(rows):
     cur.execute("update hr_ai_execution set state='cancelled',lease_until=null,error_code='MANUAL_TRIGGER_REQUIRED',error_message='新流程改为HR主动点击初筛',updater=0,updater_name='手动初筛迁移',update_time=now() at time zone 'UTC',actor_type='system' where tenant_id='zz' and application_id='hr' and id=%s and state='pending' and attempts=0",(row['execution_id'],));assert cur.rowcount==1
     cur.execute("update hr_application set state='screening_pending',revision=revision+1,updater=0,updater_name='手动初筛迁移',update_time=now() at time zone 'UTC',actor_type='system' where tenant_id='zz' and application_id='hr' and id=%s and revision=%s",(row['id'],row['revision']));assert cur.rowcount==1
 print(json.dumps({'mode':'apply' if args.apply else 'check','unstartedAutomaticTasks':len(rows)},ensure_ascii=False))
if __name__=='__main__':main()
