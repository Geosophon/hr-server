"""HR interviewer schema and exact Dataset/menu registration; never grants personnel roles."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.common.menu_structure import register_groups,leaf_navigation

SNAPSHOT=ROOT/'.local/schedule-migration.json'
FEATURES=[('appointmentList','人工面试安排','/recruitment/appointments','recruitment/appointments/index','Calendar',[
 ('calendarRetry','重试日程',['calendarRetry'],0),('calendarReconcile','核查日程',['calendarReconcile'],0),('fallback','转人工初面',['fallback'],2),('preview','匹配时间',['preview'],0),('offer','提交排期',['offer'],0),('proposals','排期方案',['adminList'],0),('proposalDetail','方案详情',['detail'],0),('cancelProposal','取消方案',['cancel'],0)]),
 ('interviewTaskList','面试任务','/my-interview/tasks','interviewers/tasks','DocumentChecked',[
 ('search','查询',['tasks'],1),('detail','任务详情',['staffDetail'],2),('confirmSlots','确认可用时段',['confirmSlots'],0),('decline','拒绝方案',['decline'],0),('download','查看简历',['download'],0),('complete','面试完成',['complete'],0),('save','评价草稿',['evaluate'],0),('submit','提交评价',['submitEvaluation'],0)])]
def norm(value):return json.loads(json.dumps(value,ensure_ascii=False,default=str))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-schedule-schema',))
   if args.apply:
    cur.execute((ROOT/'src/main/resources/db/schedule_proposal_schema.sql').read_text())
    cur.execute((ROOT/'src/main/resources/db/calendar_sync_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_schedule_proposal','hr_schedule_option','hr_calendar_sync') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   tables=dict(cur.fetchall())
   if args.apply:assert len(tables)==3 and all(value==7 for value in tables.values())
 changes=[];seq=0;base=int(time.time()*1000)*1000000
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-schedule-metadata',))
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),list(keys.values()));rows=cur.fetchall();assert len(rows)<2,'Duplicate metadata';return dict(rows[0]) if rows else None
   def upsert(table,row,keys):
    nonlocal seq
    before=read(table,{key:row[key] for key in keys})
    if before and all(norm(before.get(k))==norm(v) for k,v in row.items()):return
    if args.apply:
     if before:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[before['id']])
     else:
      seq+=1;row={'id':base+seq,**row};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),list(row.values()))
     changes.append({'table':table,'before':norm(before),'after':norm(read(table,{'id':before['id'] if before else row['id']}))})
    else:changes.append({'table':table,'operation':'update' if before else 'insert'})
   register_groups(upsert,[feature[0] for feature in FEATURES])
   upsert('zz_model',{'application_id':'hr','model_id':'schedule','model_name':'多时段人工面试排期'},['application_id','model_id'])
   for dataset in ['calendarRetry','calendarReconcile','fallback','adminList','preview','offer','detail','cancel','tasks','staffDetail','confirmSlots','decline','download','complete','evaluate','submitEvaluation']:
    upsert('zz_dataset',{'application_id':'hr','model_id':'schedule','dataset_id':dataset,'dataset_type':'bean','dataset_desc':'面试官范围校验 / '+dataset},['application_id','model_id','dataset_id'])
   for menu,label,path,component,icon,actions in FEATURES:
    upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':menu,'menu_name':label,'menu_icon':icon,'router_name':'hr_'+menu,'router_path':path,'component':component,'busi_mode':0,'is_hidden':0,**leaf_navigation(menu)},['application_id','client','menu_id'])
    for index,(button,button_label,datasets,pos) in enumerate(actions):
     if not read('zz_button',{'application_id':'hr','button_id':button}):upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':button_label,'button_label':button_label,'button_event':button,'button_icon':'Edit','button_type':'primary','button_idx':index+1},['application_id','button_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':button_label,'event':button,'icon':'Search' if button=='search' else 'Plus' if button=='increase' else 'Edit','type':'primary','seq':(index+1)*10,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
     for dataset in datasets:upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':'schedule','dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   if args.apply and changes:
    previous=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else [];merged={(x['table'],x['after']['id']):x for x in previous}
    for change in changes:
     key=(change['table'],change['after']['id'])
     if key in merged:merged[key]['after']=change['after']
     else:merged[key]=change
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr local multi-slot scheduling metadata, no personnel grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'metadataChanges':len(changes)},ensure_ascii=False))
if __name__=='__main__':main()
