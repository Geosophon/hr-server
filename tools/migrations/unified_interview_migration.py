"""Add multi-round interview data and consolidate HR menu metadata, with conflict-checked snapshots."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.migrations.interview_record_permissions_migration import inherit_record_permissions
from tools.migrations.schedule_creation_permissions_migration import inherit_creation_permissions
SNAPSHOT=ROOT/'.local/unified-interview-migration.json'
def norm(x):return json.loads(json.dumps(x,default=str,ensure_ascii=False))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');parser.add_argument('--rollback-metadata',action='store_true');args=parser.parse_args()
 if args.apply and args.rollback_metadata:parser.error('Choose one operation')
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':'hr','s':'hr'}
   if args.apply:
    cur.execute("select pg_advisory_xact_lock(hashtext('hr-unified-interviews'))")
    cur.execute((ROOT/'src/main/resources/db/unified_interview_schema.sql').read_text())
   cur.execute("select table_name from information_schema.tables where table_schema='hr' and table_name in ('hr_interview_result','hr_meeting_task')")
   tables=[r['table_name'] for r in cur.fetchall()]
 changes=[];base=int(time.time()*1000)*1000000;sequence=0
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute("select pg_advisory_xact_lock(hashtext('hr-unified-interview-metadata'))")
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),list(keys.values()))
    rows=cur.fetchall();assert len(rows)<=1,'Duplicate metadata';return dict(rows[0]) if rows else None
   def upsert(table,data,keys):
    nonlocal sequence
    before=read(table,{k:data[k] for k in keys})
    if before and all(norm(before.get(k))==norm(v) for k,v in data.items()):return
    if args.apply:
     if before:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in data)),list(data.values())+[before['id']])
     else:
      sequence+=1;data={'id':base+sequence,**data};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,data)),sql.SQL(',').join(sql.Placeholder() for _ in data)),list(data.values()))
     changes.append({'table':table,'before':norm(before),'after':norm(read(table,{'id':before['id'] if before else data['id']}))})
    else:changes.append({'table':table,'keys':{k:data[k] for k in keys}})
   if args.rollback_metadata:
    entries=json.loads(SNAPSHOT.read_text())['changes']
    for e in entries:assert norm(read(e['table'],{'id':e['after']['id']}))==e['after'],'Rollback conflict'
    for e in reversed(entries):
     if e['before']:
      data={k:v for k,v in e['before'].items() if k!='id'}
      cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(e['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in data)),list(data.values())+[e['after']['id']])
     else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(e['table'])),[e['after']['id']])
    print(json.dumps({'restored':len(entries),'businessData':'preserved; use forward repair after new results'}));return
   for menu in ('interviewList','evaluationList','appointmentList'):
    data={'application_id':'hr','client':'qw','menu_id':menu,'is_hidden':0 if menu=='appointmentList' else 1}
    if menu=='appointmentList':data['menu_name']='面试安排'
    upsert('zz_menu',data,['application_id','client','menu_id'])
   for button,label,pos in [('plan','新建面试',1),('availability','开放时段',0),('confirm','确认安排',0),('complete','面试完成',0)]:
    upsert('zz_menu_button',{'application_id':'hr','menu_id':'appointmentList','button_id':button,'label':label,'display_position':pos},['application_id','menu_id','button_id'])
   operations=[('appointmentList','applications','选择简历','schedule','applications'),('appointmentList','digitalOffer','发送数字人时段','schedule','digitalOffer'),('appointmentList','autoMeeting','自动生成会议','recruitment','autoMeeting'),('appointmentList','meetingReconcile','核查自动会议','recruitment','meetingReconcile'),('appointmentList','recordDetail','查看面试记录','recruitment','recordDetail'),('applicationList','recordDetail','查看面试记录','recruitment','recordDetail')]
   for menu,button,label,model,dataset in operations:
    upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':dataset,'dataset_type':'bean','dataset_desc':label},['application_id','model_id','dataset_id'])
    if not read('zz_button',{'application_id':'hr','button_id':button}):
     template=read('zz_button',{'application_id':'hr','button_id':'preview'});assert template
     data={k:v for k,v in template.items() if k!='id'};data.update(button_id=button,button_name=label,button_label=label,button_event=button)
     upsert('zz_button',data,['application_id','button_id'])
    template=read('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':'detail'});assert template
    data={k:v for k,v in template.items() if k!='id'};data.update(button_id=button,label=label,event=button,display_position=0,no_auth=0)
    upsert('zz_menu_button',data,['application_id','menu_id','button_id'])
    upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':model,'dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
    upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   if args.apply:
    def ensure_permission(table,row,keys):
     if not read(table,{key:row[key] for key in keys}):upsert(table,row,keys)
    inherit_record_permissions(cur,ensure_permission)
    inherit_creation_permissions(cur,ensure_permission)
   if args.apply and changes:
    old=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
    merged={(e['table'],e['after']['id']):e for e in old}
    for e in changes:
     key=(e['table'],e['after']['id'])
     if key in merged:merged[key]['after']=e['after']
     else:merged[key]=e
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr unified interviews, no personnel grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'metadataChanges':len(changes)}))
if __name__=='__main__':main()
