"""Additive first phase completion. Seeds role definitions, never assigns real employees."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.common.menu_structure import register_groups,leaf_navigation
SNAPSHOT=ROOT/'.local/completion-migration.json'
FEATURES=[
 ('applicationList','线下简历收录',None,None,'Document','offline',[
  ('offlineList','线下收录',['list'],1),('offlinePrepare','上传线下简历',['prepare'],0),('offlineDetail','收录详情',['detail'],0),('offlineParse','解析收录',['parse'],0),('offlineConfirm','确认收录',['confirm'],0),('offlineCode','生成绑定码',['code'],2)]),
 ('companyProfile','公司介绍','/settings/company','settings/company/index','OfficeBuilding','company',[
  ('search','查询',['list'],1),('increase','新增版本',['list'],1),('detail','预览',['detail'],2),('save','保存草稿',['save'],0),('publish','发布',['publish'],2),('withdraw','撤下',['withdraw'],2)]),
 ('integrationSettings','集成状态','/settings/integrations','settings/integrations/index','Connection','integration',[
  ('search','查询',['status'],1)]),
 ('privacyRequestList','资料处理申请','/operations/privacy','operations/privacy/index','Document','recruitment',[
  ('search','查询',['privacyRequests'],1),('respondPrivacy','答复请求',['respondPrivacy'],0)])]
ROLES={'hr_recruiter':'招聘HR','hr_approver':'录用审批人','hr_settings':'招聘设置管理员','hr_operator':'招聘运营人员','hr_interviewer':'面试官'}
def permitted(role,menu,button):
 if menu=='dashboard':return button=='search'
 if role=='hr_recruiter':
  if menu=='interviewerList' and button=='remove':return False # Delete needs an explicit grant; existing admin access is sufficient.
  if menu in ('jobList','applicationList','interviewList','appointmentList','evaluationList','interviewerList'):return button!='decide'
  return menu=='recruitmentConfig' and button in ('search','detail','savePolicy','publishPolicy')
 if role=='hr_approver':return menu in ('applicationList','interviewList','evaluationList') and button in ('search','detail','download','decide')
 if role=='hr_settings':return menu in ('companyProfile','jobCategoryList','agentList','llmModelList','integrationSettings') or menu=='recruitmentConfig' and button in ('search','detail','saveNotice','publishNotice','status')
 if role=='hr_operator':return menu in ('notificationList','privacyRequestList') or menu=='recruitmentConfig' and button in ('privacyRequests','respondPrivacy')
 if role=='hr_interviewer':return menu in ('myAvailability','interviewTaskList')
 return False
def norm(value):return json.loads(json.dumps(value,ensure_ascii=False,default=str))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-completion-schema',))
   if args.apply:
    cur.execute((ROOT/'src/main/resources/db/phase1_completion_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_employee_scope','hr_offline_resume','hr_claim_attempt','hr_company_profile') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   tables=dict(cur.fetchall())
   if args.apply:assert len(tables)==4 and all(value==7 for value in tables.values())
 changes=[];seq=0;base=int(time.time()*1000)*1000000
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-completion-metadata',))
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
   for menu,label,path,component,icon,model,actions in FEATURES:
    if path:upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':menu,'menu_name':label,'menu_icon':icon,'router_name':'hr_'+menu,'router_path':path,'component':component,'busi_mode':0,'is_hidden':0,**leaf_navigation(menu)},['application_id','client','menu_id'])
    upsert('zz_model',{'application_id':'hr','model_id':model,'model_name':label},['application_id','model_id'])
    for index,(button,button_label,datasets,pos) in enumerate(actions):
     if not read('zz_button',{'application_id':'hr','button_id':button}):upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':button_label,'button_label':button_label,'button_event':button,'button_icon':'Edit','button_type':'primary','button_idx':index+1},['application_id','button_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':button_label,'event':button,'icon':'Search' if button=='search' else 'Edit','type':'primary','seq':(index+1)*10+500,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
     for dataset in datasets:
      upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':dataset,'dataset_type':'bean','dataset_desc':label+' / '+dataset},['application_id','model_id','dataset_id'])
      upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':model,'dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   for menu,button,model,dataset in [('candidatePortal','claimOffline','candidatePortal','claimOffline'),('companyPortal','detail','company','current')]:
    if menu=='companyPortal':upsert('zz_menu',{'application_id':'hr','client':'h5','menu_id':menu,'menu_name':'公司介绍','router_path':'/company','component':'company','busi_mode':0,'is_hidden':1,'menu_tree':menu,'menu_seq':1,'parent_menu_id':''},['application_id','client','menu_id'])
    upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':dataset,'dataset_type':'bean','dataset_desc':'候选人公开/本人范围 / '+dataset},['application_id','model_id','dataset_id'])
    upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':'本人认领' if button=='claimOffline' else '公司介绍','event':button,'display_position':0,'open_type':0,'op':0,'no_auth':1,'seq':1},['application_id','menu_id','button_id'])
    upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':model,'dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
    upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'h5','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   for role,label in ROLES.items():
    upsert('zz_role',{'application_id':'hr','role_id':role,'role_name':label,'is_sys':0,'role_lv':10,'role_memo':'招聘业务职责；平台菜单按钮权限适用于全部职位'},['application_id','role_id'])
    upsert('zz_tenant_role',{'tenant_id':'zz','application_id':'hr','role_id':role,'status':1},['tenant_id','application_id','role_id'])
   cur.execute("select b.menu_id,b.button_id from zz_menu_button b join zz_menu m on m.application_id=b.application_id and m.menu_id=b.menu_id where b.application_id='hr' and m.client='qw'")
   for entry in cur.fetchall():
    for role in ROLES:
     if permitted(role,entry['menu_id'],entry['button_id']):upsert('zz_permission',{'tenant_id':'zz','application_id':'hr','role_id':role,'menu_id':entry['menu_id'],'button_id':entry['button_id']},['tenant_id','application_id','role_id','menu_id','button_id'])
   if args.apply and changes:
    previous=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else [];merged={(x['table'],x['after']['id']):x for x in previous}
    for change in changes:
     key=(change['table'],change['after']['id'])
     if key in merged:merged[key]['after']=change['after']
     else:merged[key]=change
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr local first phase completion; role definitions only, no user grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'metadataChanges':len(changes)},ensure_ascii=False))
if __name__=='__main__':main()
