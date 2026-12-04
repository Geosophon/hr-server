"""Local HR model/agent schema and exact Dataset registration, no personnel grants."""
import argparse,json,time,datetime
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.common.menu_structure import register_groups,leaf_navigation

SNAPSHOT=ROOT/'.local/ai-migration.json'
FEATURES=[('llmModelList','大模型管理','llmModel','models','Connection',[
 ('search','查询','list',1),('increase','新增模型','list',1),('modify','编辑','detail',2),('detail','详情','detail',0),('save','保存','save',0),('test','连接测试','test',2)]),
 ('agentList','智能体管理','agent','agents','Cpu',[
 ('search','查询','list',1),('increase','新增智能体','list',1),('modify','编辑草稿','detail',2),('detail','详情','detail',2),('save','保存','save',0),('test','交互测试','test',0),('publish','发布版本','publish',2),('disable','停用','disable',2),('enable','启用','enable',2),('history','版本记录','history',0)])]
EXTRA={'llmModel':['defaults','options'],'agent':['defaults','preview']}
BUILTINS=[('parse','简历解析'),('screen','简历初筛'),('questions','面试出题'),('director','面试控制'),('score','面试评分'),('report','报告生成'),('review','报告复核'),('recommend','职位推荐')]
def norm(x):return json.loads(json.dumps(x,default=str,ensure_ascii=False))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 tables={};seeded=0
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-ai-schema',))
   if args.apply:
    cur.execute((ROOT/'src/main/resources/db/ai_schema.sql').read_text())
    cur.execute((ROOT/'src/main/resources/db/llm_credentials_schema.sql').read_text())
    cur.execute((ROOT/'src/main/resources/db/resume_parsing_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_llm_model','hr_agent','hr_agent_version','hr_agent_step_execution','hr_resume_parse') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   tables=dict(cur.fetchall())
   if args.apply:assert len(tables)==5 and all(v==7 for v in tables.values())
   if args.apply:
    base_seed=int(time.time()*1000)*1000000+5000;now=datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
    for index,(kind,name) in enumerate(BUILTINS):
     cur.execute("select id from hr_agent where tenant_id='zz' and application_id='hr' and kind=%s",(kind,))
     if cur.fetchone():continue
     # Explicitly unbound drafts. Empty prompts resolve to the versioned server template on edit/save.
     cur.execute("insert into hr_agent (id,tenant_id,application_id,code,name,kind,description,prompt,revision,status,version_no,last_test_state,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr',%s,%s,%s,'内置协作用途；请先绑定并测试模型。','',1,'draft',0,'untested',0,'内置智能体初始化',%s,0,'内置智能体初始化',%s,'system')",(base_seed+index,'hr_'+kind,name,kind,now,now));seeded+=1
 changes=[];base=int(time.time()*1000)*1000000;seq=0
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-ai-metadata',))
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),tuple(keys.values()))
    rows=cur.fetchall();assert len(rows)<2,'Duplicate metadata';return dict(rows[0]) if rows else None
   def upsert(table,row,keys):
    nonlocal seq
    before=read(table,{k:row[k] for k in keys})
    if before and all(norm(before.get(k))==norm(v) for k,v in row.items()):return
    if args.apply:
     if before:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[before['id']])
     else:
      seq+=1;row={'id':base+seq,**row}
      cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),list(row.values()))
     changes.append({'table':table,'before':norm(before),'after':norm(read(table,{'id':before['id'] if before else row['id']}))})
    else:changes.append({'table':table,'operation':'update' if before else 'insert'})
   register_groups(upsert,[f[0] for f in FEATURES])
   for menu,label,model,path,icon,actions in FEATURES:
    upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':menu,'menu_name':label,'menu_icon':icon,'router_name':'hr_'+menu,'router_path':'/settings/'+path,'component':'settings/'+path+'/index','busi_mode':0,'is_hidden':0,**leaf_navigation(menu)},['application_id','client','menu_id'])
    upsert('zz_model',{'application_id':'hr','model_id':model,'model_name':label},['application_id','model_id'])
    for ds in dict.fromkeys([a[2] for a in actions]+EXTRA.get(model,[])):
     upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':ds,'dataset_type':'sql' if ds=='list' else 'bean','dataset_desc':label+' / '+ds},['application_id','model_id','dataset_id'])
    for index,(button,button_label,ds,pos) in enumerate(actions):
     if not read('zz_button',{'application_id':'hr','button_id':button}):upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':button_label,'button_label':button_label,'button_event':button,'button_icon':'Connection','button_type':'primary','button_idx':index+1},['application_id','button_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':button_label,'event':button,'icon':'Search' if button=='search' else 'Plus' if button=='increase' else 'Connection' if button=='test' else 'Edit','type':'primary','seq':(index+1)*10,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':model,'dataset_id':ds},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
    for ds in ['defaults']:upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':'search','model_id':model,'dataset_id':ds},['application_id','menu_id','button_id','model_id','dataset_id'])
    if model=='agent':
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':'search','model_id':'llmModel','dataset_id':'options'},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':'test','model_id':'agent','dataset_id':'preview'},['application_id','menu_id','button_id','model_id','dataset_id'])
   if args.apply and changes:
    old=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else [];merged={(x['table'],x['after']['id']):x for x in old}
    for x in changes:
     key=(x['table'],x['after']['id'])
     if key in merged:merged[key]['after']=x['after']
     else:merged[key]=x
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr local AI configuration; no keys or personnel grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'seededDrafts':seeded,'metadataChanges':len(changes)},ensure_ascii=False))
if __name__=='__main__':main()
