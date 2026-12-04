"""Idempotent operator migration for the agreed HR system component menus.
Runtime database access stays in existing Platform-SD Anyline Datasets.
"""
from pathlib import Path
import argparse, datetime, importlib.util, json, time
import psycopg2
import yaml
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.common.menu_structure import MENU_ICONS
from tools.migrations.database_config import database_target

ROOT = Path(__file__).resolve().parents[2]
CONFIG = yaml.safe_load((ROOT/'src/main/resources/app-dev.yml').read_text())
MENUS = [('userList','用户管理','User'),('constantList','常量管理','Collection'),
 ('organization','组织管理','OfficeBuilding'),('buttonList','按钮管理','Mouse'),
 ('menuList','菜单管理','Grid'),('roleList','角色管理','Avatar'),
 ('permission','权限管理','Lock'),('positionList','岗位管理','Suitcase'),('rankList','职级管理','Medal')]
EDITORS = [('userIncrease','用户编辑'),('constantIncrease','常量编辑'),('menuIncrease','菜单编辑'),('roleIncrease','角色编辑')]
LEGACY = ['application','database','tenant','dataModel','dataset']
ALLOWED_BUTTONS = {'search','detail','increase','modify','remove','oper001','audit','reset','save'}
SNAPSHOT = ROOT/'.local/system-components-migration.json'

def normalized(value):
 return json.loads(json.dumps(value, default=str, ensure_ascii=False))

def connect():
 c=CONFIG['anyline']['datasource']
 return psycopg2.connect(**database_target(c),user=c['username'],
  password=c['password'],options='-c search_path='+c['username'],connect_timeout=8)

def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');parser.add_argument('--rollback',action='store_true');args=parser.parse_args()
 if args.apply and args.rollback:parser.error('Choose apply or rollback')
 connection=connect(); changes=[]; base=int(time.time()*1000)*1000000; sequence=0
 with connection:
  with connection.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-system-components',))
   def read(table, keys):
    query=sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys))
    cur.execute(query,tuple(keys.values()));result=cur.fetchall()
    if len(result)>1:raise RuntimeError('Duplicate migration key '+table+' '+str(keys))
    return dict(result[0]) if result else None
   def params(row):return [Json(v) if isinstance(v,(dict,list)) else v for v in row.values()]
   def upsert(table, record, keys):
    nonlocal sequence
    old=read(table,{k:record[k] for k in keys})
    if old and all(normalized(old.get(k))==normalized(v) for k,v in record.items()):return
    if args.apply:
     if old:
      cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in record)), params(record)+[old['id']])
     else:
      sequence+=1;record={'id':base+sequence,**record}
      cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,record)),sql.SQL(',').join(sql.Placeholder() for _ in record)),params(record))
     after=read(table,{'id':old['id'] if old else record['id']})
     changes.append({'table':table,'before':normalized(old),'after':normalized(after)})
    else:changes.append({'table':table,'operation':'update' if old else 'insert'})
   if args.rollback:
    snapshot=json.loads(SNAPSHOT.read_text())
    # Detect external edits before changing any row, so rollback is all-or-nothing.
    for change in snapshot['changes']:
     now=read(change['table'],{'id':change['after']['id']})
     if normalized(now)!=change['after']:raise RuntimeError('Rollback conflict '+change['table']+' '+str(change['after']['id']))
    for change in reversed(snapshot['changes']):
     if change['before']:
      row=change['before'];cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(change['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row if k!='id')),params({k:v for k,v in row.items() if k!='id'})+[row['id']])
     else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(change['table'])),(change['after']['id'],))
    print(json.dumps({'mode':'rollback','restoredRows':len(snapshot['changes'])}));return
   cur.execute('select tenant_id from zz_tenant where tenant_id=%s',('zz',));assert cur.fetchone()
   for table in ['zz_organization','zz_position','zz_rank']:
    cur.execute('select count(*) as n from information_schema.tables where table_schema=current_user and table_name=%s',(table,));assert cur.fetchone()['n']==1,'Missing platform schema '+table
   for code,label,icon in MENUS:
    source=read('zz_menu',{'application_id':'default','client':'pc','menu_id':code})
    if not source:raise RuntimeError('Missing source menu '+code)
    upsert('zz_busi_component',{'application_id':'default','menu_id':code,'code':code,'menu_name':label},['application_id','code'])
   upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':'system','menu_name':'系统管理','menu_icon':MENU_ICONS['system'],'menu_tree':'system','router_name':'hrSystem','router_path':'/system','component':'Layout','menu_seq':90,'is_hidden':0,'busi_mode':0},['application_id','client','menu_id'])
   for legacy in LEGACY:
    old=read('zz_menu',{'application_id':'hr','client':'qw','menu_id':legacy})
    if old:upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':legacy,'is_hidden':1},['application_id','client','menu_id'])
   for index,(code,label,icon) in enumerate(MENUS+[(x,y,'Edit') for x,y in EDITORS]):
    upsert('zz_menu',{'application_id':'hr','client':'qw','menu_id':code,'menu_name':label,'menu_icon':MENU_ICONS.get(code,icon),
     'menu_tree':'system/'+code,'parent_menu_id':'system','router_name':'hr_'+code,'router_path':'/system/'+code,
     'component':code,'busi_component':code,'busi_mode':2,'menu_seq':index+1,'is_hidden':int(index>=len(MENUS))},['application_id','client','menu_id'])
    cur.execute('select * from zz_menu_button where application_id=%s and menu_id=%s',('default',code));buttons=[dict(b) for b in cur.fetchall() if b['button_id'] in ALLOWED_BUTTONS]
    if not buttons:raise RuntimeError('Missing source buttons '+code)
    for source in buttons:
     button=source['button_id']
     standard=read('zz_button',{'application_id':'default','button_id':button})
     if standard and not read('zz_button',{'application_id':'hr','button_id':button}):
      upsert('zz_button',{k:('hr' if k=='application_id' else v) for k,v in standard.items() if k!='id'},['application_id','button_id'])
     row={k:v for k,v in source.items() if k not in ['id','founder','founder_name','found_time','updater','updater_name','update_time']}
     row.update(application_id='hr',p_menu_id=code,p_button_id=button,p_application_id='default')
     if not row.get('event'):row['event']=button
     if code=='userList' and button=='increase':row.update(open_type=1,open_menu_id='userIncrease',op=4)
     if row.get('open_menu_id') in dict(EDITORS):row['open_menu_path']='/system/'+row['open_menu_id']
     upsert('zz_menu_button',row,['application_id','menu_id','button_id'])
     upsert('zz_menu_button_op',{'application_id':'hr','menu_id':code,'button_id':button,'model_id':'busiComponent','dataset_id':'forward','d_application_id':'default'},['application_id','menu_id','button_id','model_id','dataset_id','d_application_id'])
     upsert('zz_tenant_menu_button',{'application_id':'hr','tenant_id':'zz','client':'qw','menu_id':code,'button_id':button},['application_id','tenant_id','client','menu_id','button_id'])
   if args.apply and changes:
    # Preserve earlier original state if apply adds further rows after a first run.
    if SNAPSHOT.exists():
     previous=json.loads(SNAPSHOT.read_text());oldchanges={(x['table'],x['after']['id']):x for x in previous['changes']}
     for change in changes:
      k=(change['table'],change['after']['id'])
      if k in oldchanges:oldchanges[k]['after']=change['after']
      else:oldchanges[k]=change
     changes=list(oldchanges.values())
    SNAPSHOT.parent.mkdir(exist_ok=True);SNAPSHOT.write_text(json.dumps({'scope':'hr/qw menus and two source component catalog entries','changes':changes},ensure_ascii=False,indent=2)+'\n');SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','changedRows':len(changes),'snapshot':str(SNAPSHOT.relative_to(ROOT)) if args.apply else None},ensure_ascii=False));connection.close()

if __name__=='__main__':main()
