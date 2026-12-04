"""HR job schema and metadata operator. Runtime reads/writes use Anyline only.
Metadata rollback is conflict-checked; business tables/history are never dropped.
"""
import argparse, json, time
from pathlib import Path
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import register_groups, leaf_navigation

SNAPSHOT=ROOT/'.local/jobs-migration.json'
ACTIONS={'search':('查询','Search',1,'list'), 'increase':('新增职位','Plus',1,'list'),
 'modify':('编辑','Edit',2,'detail'), 'detail':('详情','Document',2,'detail'),
 'save':('保存草稿','Check',0,'save'), 'publish':('发布','Promotion',2,'publish'),
 'close':('撤销','CircleClose',2,'close'), 'delete':('删除','Delete',2,'delete'), 'history':('版本','Clock',2,'history')}

def normalized(value):return json.loads(json.dumps(value,default=str,ensure_ascii=False))
def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');parser.add_argument('--rollback-metadata',action='store_true');args=parser.parse_args()
 if args.apply and args.rollback_metadata:parser.error('Choose one operation')
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-jobs-schema',))
   if args.apply:cur.execute((ROOT/'src/main/resources/db/business_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_job','hr_job_version') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   audit=dict(cur.fetchall())
   if args.apply:assert audit=={'hr_job':7,'hr_job_version':7}
 changes=[];sequence=0;base=int(time.time()*1000)*1000000
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-jobs-metadata',))
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),tuple(keys.values()))
    rows=cur.fetchall();assert len(rows)<2,'Duplicate metadata key';return dict(rows[0]) if rows else None
   def values(row):return [Json(v) if isinstance(v,(dict,list)) else v for v in row.values()]
   def upsert(table,row,keys):
    nonlocal sequence
    before=read(table,{k:row[k] for k in keys})
    if before and all(normalized(before.get(k))==normalized(v) for k,v in row.items()):return
    if args.apply:
     if before:
      cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),values(row)+[before['id']])
     else:
      sequence+=1;row={'id':base+sequence,**row}
      cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),values(row))
     after=read(table,{'id':before['id'] if before else row['id']});changes.append({'table':table,'before':normalized(before),'after':normalized(after)})
    else:changes.append({'table':table,'operation':'update' if before else 'insert'})
   if args.rollback_metadata:
    entries=json.loads(SNAPSHOT.read_text())['changes']
    for entry in entries:
     assert normalized(read(entry['table'],{'id':entry['after']['id']}))==entry['after'],'Rollback conflict'
    for entry in reversed(entries):
     if entry['before']:
      row={k:v for k,v in entry['before'].items() if k!='id'}
      cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),values(row)+[entry['before']['id']])
     else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])),(entry['after']['id'],))
    print(json.dumps({'mode':'rollback-metadata','restoredRows':len(entries),'businessTablesPreserved':True}));return
   assert read('zz_tenant_application',{'application_id':'hr','tenant_id':'zz'})
   register_groups(upsert, ['jobList'])
   for client,code,label,path,component,parent,icon,seq in [
    ('qw','jobList','职位管理','/recruitment/jobs','recruitment/jobs/index','recruitment','Document',1),
    ('h5','jobPortal','公开职位','/','portal/index','','Document',2)]:
    upsert('zz_menu',{'application_id':'hr','client':client,'menu_id':code,'menu_name':label,'menu_tree':parent+'/'+code if parent else code,
     'parent_menu_id':parent,'menu_icon':icon,'router_name':'hr_'+code,'router_path':path,'component':component,'busi_mode':0,'is_hidden':0,'menu_seq':seq,**(leaf_navigation(code) if client=='qw' else {})},['application_id','client','menu_id'])
   upsert('zz_model',{'application_id':'hr','model_id':'job','model_name':'招聘职位'},['application_id','model_id'])
   for name in ['list','departments','categories','detail','save','publish','close','delete','history','publicList','publicDetail']:
    upsert('zz_dataset',{'application_id':'hr','model_id':'job','dataset_id':name,'dataset_type':'sql' if name=='list' else 'bean','dataset_desc':'招聘职位 / '+name},['application_id','model_id','dataset_id'])
   for client,menu,buttons in [('qw','jobList',ACTIONS),('h5','jobPortal',{'search':('查询职位','Search',0,'publicList'),'detail':('职位详情','Document',0,'publicDetail')})]:
    for index,(button,(label,icon,pos,ds)) in enumerate(buttons.items()):
     # Existing common definitions are reused; feature actions absent from hr are registered narrowly.
     if not read('zz_button',{'application_id':'hr','button_id':button}):
      upsert('zz_button',{'application_id':'hr','button_id':button,'button_name':label,'button_label':label,'button_event':button,'button_icon':icon,'button_type':'primary','button_idx':index+1},['application_id','button_id'])
     upsert('zz_menu_button',{'application_id':'hr','menu_id':menu,'button_id':button,'label':label,'event':button,'icon':icon,'type':'primary',
      'seq':(index+1)*10,'display_position':pos,'open_type':0,'op':0,'no_auth':0,'link':int(pos==2),'text':int(pos==2)},['application_id','menu_id','button_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':menu,'button_id':button,'model_id':'job','dataset_id':ds},['application_id','menu_id','button_id','model_id','dataset_id'])
     upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':client,'menu_id':menu,'button_id':button},['tenant_id','application_id','client','menu_id','button_id'])
   if args.apply and changes:
    previous=json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
    merged={(x['table'],x['after']['id']):x for x in previous}
    for x in changes:
     key=(x['table'],x['after']['id'])
     if key in merged:merged[key]['after']=x['after']
     else:merged[key]=x
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr job feature','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','metadataChanges':len(changes),'auditColumns':audit},ensure_ascii=False))
if __name__=='__main__':main()
