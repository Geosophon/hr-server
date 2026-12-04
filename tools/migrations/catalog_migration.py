"""HR category/schema operator; runtime operations stay with Anyline/Datasets."""
import argparse, datetime, json, time
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import register_groups, leaf_navigation

SNAPSHOT=ROOT/'.local/catalog-migration.json'
REFERENCE=[
 ('development','技术研发',[('backend','后端'),('frontend','前端'),('fullstack','全栈'),('mobile','移动端'),('testing','测试'),('infrastructure','运维与基础设施')]),
 ('ai_data','AI与数据',[('algorithm','算法'),('llm_app','大模型应用'),('data_engineering','数据工程'),('data_analysis','数据分析')]),
 ('spatial','GIS与空间信息',[('gis','GIS开发'),('visualization_3d','三维可视化'),('remote_sensing','遥感'),('spatial_data','空间数据处理')]),
 ('product_solution','产品与解决方案',[('product','产品管理'),('solution','行业解决方案'),('presales','售前技术'),('experience','用户体验')]),
 ('delivery','项目与交付',[('project','项目管理'),('implementation','实施交付'),('support','技术支持'),('customer_success','客户成功')]),
 ('business','商务与运营',[('sales','销售'),('marketing','市场'),('commerce','商务'),('operation','运营')]),
 ('corporate','职能管理',[('hr','人力资源'),('finance','财务'),('administration','行政'),('legal','法务')]),
]
def norm(value):return json.loads(json.dumps(value,default=str,ensure_ascii=False))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 base=int(time.time()*1000)*1000000;seeded=0;schema=False
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-catalog-schema',))
   if args.apply:cur.execute((ROOT/'src/main/resources/db/catalog_schema.sql').read_text())
   cur.execute("select to_regclass('hr.hr_job_category') is not null");schema=cur.fetchone()[0]
   if schema:
    cur.execute("select count(*) from information_schema.columns where table_schema='hr' and table_name='hr_job_category' and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time')")
    assert cur.fetchone()[0]==7
    cur.execute("select count(*) from hr_job_category where tenant_id='zz' and application_id='hr'")
    if args.apply and cur.fetchone()[0]==0:
     now=datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)
     for position,(code,label,children) in enumerate(REFERENCE):
      seeded+=1;parent=base+seeded
      rows=[(parent,None,code,label,position)]
      for index,(child,name) in enumerate(children):seeded+=1;rows.append((base+seeded,parent,code+'_'+child,name,index))
      for identifier,parent_id,c,name,order in rows:
       cur.execute("insert into hr_job_category (id,tenant_id,application_id,parent_id,code,name,status,sort_order,revision,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values (%s,'zz','hr',%s,%s,%s,'enabled',%s,1,0,'分类参考初始化',%s,0,'分类参考初始化',%s,'system')",(identifier,parent_id,c,name,order,now,now))
 changes=[];seq=seeded+100
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-catalog-metadata',))
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),tuple(keys.values()))
    values=cur.fetchall();assert len(values)<=1,'Duplicate metadata';return dict(values[0]) if values else None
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
   register_groups(upsert,['jobCategoryList'])
   upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':'jobCategoryList','menu_name':'职位分类','menu_icon':'Collection','router_name':'hr_jobCategoryList','router_path':'/settings/categories','component':'settings/categories/index','busi_mode':0,'is_hidden':0,**leaf_navigation('jobCategoryList')},['application_id','client','menu_id'])
   upsert('zz_model',{'application_id':'hr','model_id':'jobCategory','model_name':'职位分类'},['application_id','model_id'])
   for name in ['list','detail','save','options']:upsert('zz_dataset',{'application_id':'hr','model_id':'jobCategory','dataset_id':name,'dataset_type':'sql' if name=='list' else 'bean','dataset_desc':'职位分类 / '+name},['application_id','model_id','dataset_id'])
   upsert('zz_dataset',{'application_id':'hr','model_id':'job','dataset_id':'categories','dataset_type':'bean','dataset_desc':'职位选择有效叶子分类'},['application_id','model_id','dataset_id'])
   for i,(button,label,dataset,pos) in enumerate([('search','查询','list',1),('increase','新增分类','list',1),('modify','编辑','detail',2),('detail','详情','detail',0),('save','保存','save',0)]):
    assert read('zz_button',{'application_id':'hr','button_id':button}), 'Missing standard button'
    upsert('zz_menu_button',{'application_id':'hr','menu_id':'jobCategoryList','button_id':button,'label':label,'event':button,'icon':'Search' if button=='search' else 'Plus' if button=='increase' else 'Edit','type':'primary','seq':(i+1)*10,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
    upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'jobCategoryList','button_id':button,'model_id':'jobCategory','dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
    upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':'jobCategoryList','button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   for menu,model,dataset in [('jobCategoryList','jobCategory','options'),('jobList','job','categories')]:upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':'search','model_id':model,'dataset_id':dataset},['application_id','menu_id','button_id','model_id','dataset_id'])
   if args.apply and changes:
    old=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else [];merged={(x['table'],x['after']['id']):x for x in old}
    for x in changes:
     key=(x['table'],x['after']['id'])
     if key in merged:merged[key]['after']=x['after']
     else:merged[key]=x
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr categories, no real staff grants','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','schemaPresent':schema,'seededCategories':seeded,'metadataChanges':len(changes)},ensure_ascii=False))
if __name__=='__main__':main()
