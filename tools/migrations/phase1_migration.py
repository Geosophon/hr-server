"""Idempotent development migration for the user-authorized complete first phase.
Runtime uses Anyline. This operator does not grant data access to real employees.
"""
import argparse,datetime,json,time
from psycopg2 import sql
from psycopg2.extras import Json,RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.common.menu_structure import register_groups, leaf_navigation, LABELS

SNAPSHOT=ROOT/'.local/phase1-migration.json'
MENUS=[('applicationList','投递管理','applications','Document',2),('interviewList','初面管理','interviews','VideoCamera',3),('appointmentList','二面安排','appointments','Calendar',4),('evaluationList','面试评价','evaluations','EditPen',5),('recruitmentConfig','招聘配置','policies','Setting',6),('notificationList','通知任务','notifications','Bell',7)]
ACTIONS={
 'applicationList':{'search':('查询','applications',1),'detail':('详情','detail',2),'screen':('初筛','runScreen',2),'audit':('初筛复核','screen',2),'invite':('初面邀约','invite',2),'retry':('重试AI','retry',2),'close':('关闭申请','close',2),'download':('查看简历','download',0),'decide':('录用确认','decide',2)},
 'interviewList':{'search':('查询','interviews',1),'detail':('面试记录','interviewDetail',2),'review':('人工复核','review',2),'retry':('重试评分','retry',2),'prepareQuestions':('准备题目','prepareQuestions',2),'generateQuestions':('智能出题','generateQuestions',2),'download':('查看资产','download',0)},
 'appointmentList':{'noShow':('核实未参加','noShow',2),'search':('查询','appointments',1),'plan':('安排人工面试','plan',1),'detail':('预约详情','appointmentDetail',2),'confirm':('确认安排','confirm',2),'cancel':('取消','cancel',2),'reschedule':('改期','reschedule',2),'meeting':('会议安排','meeting',2),'complete':('面试完成','complete',2),'availability':('可用时段','availability',1)},
 'evaluationList':{'search':('查询','evaluations',1),'detail':('查看评价','evaluationDetail',2),'save':('保存草稿','evaluate',2),'submit':('提交评价','submitEvaluation',2)},
 'recruitmentConfig':{'saveNotice':('新增告知','saveNotice',1),'publishNotice':('发布告知','publishNotice',2),'privacyRequests':('资料处理申请','privacyRequests',1),'respondPrivacy':('答复请求','respondPrivacy',0),'search':('查询','policies',1),'savePolicy':('保存配置','savePolicy',1),'publishPolicy':('发布配置','publishPolicy',2),'detail':('配置详情','policyDetail',2),'status':('接入状态','status',1)},
 'notificationList':{'reconcile':('人工对账','reconcileTask',2),'search':('查询','notifications',1),'detail':('任务详情','taskDetail',2),'retry':('重试','retryTask',2)}
}
AUTH=['methods','captcha','wechatUrl','acceptPolicy','policy','send','login','session','logout']
PORTAL=['claimOffline','confirmResume','timeOptions','chooseTime','parseResume','resumeParse','markNoticeRead','privacyHistory','privacyRequest','profile','saveProfile','resumes','saveResume','prepareUpload','download','applications','apply','detail','withdraw','available','pick','confirm','decline','notices']
INTERVIEW=['prepare','start','heartbeat','transcript','finish','recover']
def norm(x):return json.loads(json.dumps(x,default=str,ensure_ascii=False))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');parser.add_argument('--schema-only',action='store_true');args=parser.parse_args()
 tables={}
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-phase1-schema',))
   if args.apply:
    cur.execute((ROOT/'src/main/resources/db/recruitment_schema.sql').read_text())
    cur.execute("select count(*) from hr_recruitment_policy where tenant_id='zz' and application_id='hr' and kind='privacy'")
    if cur.fetchone()[0]==0:
     identifier=int(time.time()*1000)*1000000;now=datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
     value={'title':'开发环境招聘资料告知','content':'本环境用于功能联调，请勿填写真实个人资料。仅使用合成简历和测试手机号；记录用于验证身份、投递、面试与预约功能。正式招聘的处理目的、采集、联系人和留存政策须由企业发布后启用。','developmentOnly':True}
     cur.execute("insert into hr_recruitment_policy (id,tenant_id,application_id,kind,status,revision,version_no,snapshot,development_only,published_at,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr','privacy','published',1,1,%s,true,%s,0,'开发迁移',%s,0,'开发迁移',%s,'system')",(identifier,Json(value),now,now,now))
   if args.apply:
    cur.execute("select count(*) from hr_recruitment_policy where tenant_id='zz' and application_id='hr' and kind='capture'")
    if cur.fetchone()[0]==0:
     identifier=int(time.time()*1000)*1000000+1;now=datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
     value={'title':'开发环境面试采集说明','content':'仅供合成功能测试。本场保存对话文字，告知节点最多3张照片，不录像、不进行人脸或情绪识别。勿提交真实个人资料。正式采集及留存策略须经企业审核发布。','retentionDays':1,'supportContact':'开发联调人员（非正式招聘联系）','developmentOnly':True,'approved':False}
     cur.execute("insert into hr_recruitment_policy (id,tenant_id,application_id,kind,status,revision,version_no,snapshot,development_only,published_at,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr','capture','published',1,1,%s,true,%s,0,'开发迁移',%s,0,'开发迁移',%s,'system')",(identifier,Json(value),now,now,now))
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in (select tablename from pg_tables where schemaname='hr') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   tables=dict(cur.fetchall());assert all(x==7 for x in tables.values())
 if args.schema_only:print(json.dumps({'mode':'apply-schema' if args.apply else 'check','tables':len(tables),'auditFieldsValid':True}));return
 changes=[];sequence=0;base=int(time.time()*1000)*1000000
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-phase1-metadata',))
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),tuple(keys.values()));rows=cur.fetchall();assert len(rows)<2;return dict(rows[0]) if rows else None
   def values(row):return [Json(v) if isinstance(v,(dict,list)) else v for v in row.values()]
   def upsert(table,row,keys):
    nonlocal sequence
    old=read(table,{k:row[k] for k in keys})
    if old and all(norm(old.get(k))==norm(v) for k,v in row.items()):return
    if args.apply:
     if old:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),values(row)+[old['id']])
     else:
      sequence+=1;row={'id':base+sequence,**row};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),values(row))
     new=read(table,{'id':old['id'] if old else row['id']});changes.append({'table':table,'before':norm(old),'after':norm(new)})
    else:changes.append({'table':table,'operation':'update' if old else 'insert','keys':{k:row[k] for k in keys},'fields':[k for k,v in row.items() if not old or norm(old.get(k))!=norm(v)]})
   app=read('zz_application',{'application_id':'hr'})
   clients=dict(app['client']);clients.setdefault('service',{'clientId':'service','clientName':'已签名服务回调','homePath':'/'})
   upsert('zz_application',{'application_id':'hr','client':clients},['application_id'])
   upsert('zz_model',{'application_id':'hr','model_id':'interviewProvider','model_name':'已签名数字人桥接'},['application_id','model_id'])
   upsert('zz_dataset',{'application_id':'hr','model_id':'interviewProvider','dataset_id':'events','dataset_type':'bean','dataset_desc':'HR定义的签名回调协议，非推测九思原生格式'},['application_id','model_id','dataset_id'])
   for model,label in [('candidateAuth','候选人认证'),('candidatePortal','候选人招聘'),('candidateInterview','候选人初面'),('recruitment','招聘流程')]:
    upsert('zz_model',{'application_id':'hr','model_id':model,'model_name':label},['application_id','model_id'])
   register_groups(upsert, [m[0] for m in MENUS])
   for code,label,ds,icon,seq in MENUS:
    upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':code,'menu_name':LABELS.get(code,label),'menu_icon':icon,'router_name':'hr_'+code,'router_path':'/recruitment/'+ds,'component':'recruitment/'+ds+'/index','busi_mode':0,'is_hidden':0,**leaf_navigation(code)},['application_id','client','menu_id'])
   for menu,actions in ACTIONS.items():
    for index,(button,(label,ds,pos)) in enumerate(actions.items()):
     if not read('zz_button',{'application_id':'hr','button_id':button}):upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':label,'button_label':label,'button_event':button,'button_icon':'Edit','button_type':'primary','button_idx':index+1},['application_id','button_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':label,'event':button,'icon':'Search' if button=='search' else 'Plus' if pos==1 else 'Edit','type':'primary','seq':(index+1)*10,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':'recruitment','dataset_id':ds},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
     upsert('zz_dataset',{'application_id':'hr','model_id':'recruitment','dataset_id':ds,'dataset_type':'sql' if button=='search' else 'bean','dataset_desc':{'retry':'重试智能体执行','download':'读取授权招聘资产'}.get(ds,label)},['application_id','model_id','dataset_id'])
   for model,methods in [('candidateAuth',AUTH),('candidatePortal',PORTAL),('candidateInterview',INTERVIEW)]:
    upsert('zz_menu',{'application_id':'hr','client':'h5','menu_id':model,'menu_name':model,'menu_tree':model,'router_name':'hr_'+model,'router_path':'/'+model,'component':'portal/index','busi_mode':0,'is_hidden':1,'menu_seq':99},['application_id','client','menu_id'])
    for method in methods:
     upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':method,'dataset_type':'bean','dataset_desc':'候选人独立认证/归属'},['application_id','model_id','dataset_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':model,'button_id':method,'label':method,'event':method,'seq':10,'display_position':0,'open_type':0,'no_auth':0},['application_id','menu_id','button_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':model,'button_id':method,'model_id':model,'dataset_id':method},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'h5','menu_id':model,'button_id':method},['tenant_id','application_id','client','menu_id','button_id'])
   if args.apply and changes:
    previous=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else [];merged={(x['table'],x['after']['id']):x for x in previous}
    for x in changes:
     k=(x['table'],x['after']['id'])
     if k in merged:merged[k]['after']=x['after']
     else:merged[k]=x
    SNAPSHOT.write_text(json.dumps({'scope':'hr first phase, no real staff grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','metadataChanges':len(changes),'tables':len(tables),'pending':changes if not args.apply else []},ensure_ascii=False))
if __name__=='__main__':main()
