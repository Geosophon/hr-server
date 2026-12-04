"""Add Offer tables and Dataset/menu definitions; never assign employees or send offers."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
from tools.common.menu_structure import register_groups,leaf_navigation
BACKUP=ROOT/'.local/offer-migration.json'
ACTIONS={
 'search':('查询','list',1,'sql'),'templates':('Offer模板','templates',0,'sql'),
 'increase':('新增Offer','applications',1,'bean'),'options':('选项','options',0,'bean'),
 'detail':('详情','detail',2,'bean'),'save':('保存草稿','save',0,'bean'),
 'preview':('预览','preview',0,'bean'),'approve':('确认录用及条款','approve',0,'bean'),
 'send':('发出Offer','send',0,'bean'),'recordResponse':('登记线下回复','recordResponse',0,'bean'),
 'revoke':('撤销','revoke',0,'bean'),'reopen':('重新发出','reopen',0,'bean'),
 'cancelAcceptance':('取消录用','cancelAcceptance',0,'bean'),'exitToInterview':('继续面试','exitToInterview',0,'bean'),
 'templateDetail':('模板详情','templateDetail',0,'bean'),'saveTemplate':('保存模板','saveTemplate',0,'bean'),
 'setTemplateStatus':('模板状态','setTemplateStatus',0,'bean'),'prepareAttachment':('上传附件','prepareAttachment',0,'bean'),
 'download':('下载附件','download',0,'bean')}
TEMPLATE_BUTTONS={'templates','templateDetail','saveTemplate','setTemplateStatus'}
def norm(value):return json.loads(json.dumps(value,ensure_ascii=False,default=str))
def main():
 parser=argparse.ArgumentParser();modes=parser.add_mutually_exclusive_group();modes.add_argument('--apply',action='store_true');modes.add_argument('--rollback',action='store_true');args=parser.parse_args()
 tables={}
 if not args.rollback:
  with connect(CONFIG['hr.bootstrap']['business']) as db:
   with db.cursor() as cur:
    cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
    cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-schema'))")
    if args.apply:cur.execute((ROOT/'src/main/resources/db/offer_schema.sql').read_text())
    cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_offer','hr_offer_version','hr_offer_template','hr_offer_template_version') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
    tables=dict(cur.fetchall())
    if args.apply:assert len(tables)==4 and all(n==7 for n in tables.values())
 changes=[];base=int(time.time()*1000)*1000000
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-metadata'))")
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),list(keys.values()));rows=cur.fetchall();assert len(rows)<2;return dict(rows[0]) if rows else None
   def upsert(table,row,keys):
    before=read(table,{k:row[k] for k in keys})
    if before and all(norm(before.get(k))==norm(v) for k,v in row.items()):return
    if not args.apply:changes.append({'table':table,'operation':'update' if before else 'insert'});return
    if before:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[before['id']])
    else:
     row={'id':base+len(changes)+1,**row};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),list(row.values()))
    changes.append({'table':table,'before':norm(before),'after':norm(read(table,{'id':before['id'] if before else row['id']}))})
   if args.rollback:
    saved=json.loads(BACKUP.read_text())['changes']
    for entry in saved:assert norm(read(entry['table'],{'id':entry['after']['id']}))==entry['after'],'Metadata changed; use forward repair'
    for entry in reversed(saved):
     if entry['before']:
      row={k:v for k,v in entry['before'].items() if k!='id'};cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[entry['before']['id']])
     else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])),[entry['after']['id']])
    print(json.dumps({'mode':'rollback-metadata','restoredRows':len(saved),'businessHistoryPreserved':True}));return
   register_groups(upsert,['offerList'])
   upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':'offerList','menu_name':'Offer管理','menu_icon':'DocumentChecked','router_name':'hr_offerList','router_path':'/recruitment/offers','component':'recruitment/offers/index','busi_mode':0,'is_hidden':0,**leaf_navigation('offerList')},['application_id','client','menu_id'])
   upsert('zz_model',{'application_id':'hr','model_id':'offer','model_name':'Offer管理'},['application_id','model_id'])
   def action(menu,button,label,target,position,kind='bean',client='qw',model='offer'):
    if not read('zz_button',{'application_id':'hr','button_id':button}):upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':label,'button_label':label,'button_event':button,'button_icon':'Edit','button_type':'primary','button_idx':1},['application_id','button_id'])
    upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':target,'dataset_type':kind,'dataset_desc':'Offer / '+target},['application_id','model_id','dataset_id'])
    upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':label,'event':button,'icon':'Edit','type':'primary','seq':500+list(ACTIONS).index(button)*10 if menu=='offerList' else 650,'display_position':position,'open_type':0,'op':0,'no_auth':int(client=='h5'),'link':int(position==2),'text':int(position==2)},['application_id','menu_id','button_id'])
    upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':model,'dataset_id':target},['application_id','menu_id','button_id','model_id','dataset_id'])
    upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':client,'menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   for button,(label,target,position,kind) in ACTIONS.items():action('offerList',button,label,target,position,kind)
   upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'offerList','button_id':'search','model_id':'offer','dataset_id':'options'},['application_id','menu_id','button_id','model_id','dataset_id'])
   action('applicationList','createOffer','创建Offer','save',2)
   action('applicationList','offerDetail','查看Offer','detail',2)
   for button in ['offerDetail','offerRespond','offerDownload']:action('candidatePortal',button,'本人Offer',button,0,client='h5',model='candidatePortal')
   for role in ['hr_recruiter','hr_approver','hr_settings']:
    for button in ACTIONS:
     permitted=(role=='hr_recruiter' and button not in TEMPLATE_BUTTONS|{'approve','cancelAcceptance'}) or (role=='hr_approver' and button in {'search','options','detail','preview','approve','cancelAcceptance','download'}) or (role=='hr_settings' and button in TEMPLATE_BUTTONS)
     if permitted:upsert('zz_permission',{'tenant_id':'zz','application_id':'hr','role_id':role,'menu_id':'offerList','button_id':button},['tenant_id','application_id','role_id','menu_id','button_id'])
    for button in (['createOffer','offerDetail'] if role=='hr_recruiter' else ['offerDetail'] if role=='hr_approver' else []):upsert('zz_permission',{'tenant_id':'zz','application_id':'hr','role_id':role,'menu_id':'applicationList','button_id':button},['tenant_id','application_id','role_id','menu_id','button_id'])
   if args.apply and changes:
    saved=json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else [];merged={(e['table'],e['after']['id']):e for e in saved}
    for entry in changes:
     key=(entry['table'],entry['after']['id'])
     if key in merged:merged[key]['after']=entry['after']
     else:merged[key]=entry
    BACKUP.parent.mkdir(exist_ok=True);BACKUP.write_text(json.dumps({'changes':list(merged.values()),'scope':'hr/zz Offer metadata only; no employee grants or candidate decisions'},ensure_ascii=False,indent=2)+'\n');BACKUP.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'metadataChanges':len(changes),'employeeGrantsUnchanged':True},ensure_ascii=False))
if __name__=='__main__':main()
