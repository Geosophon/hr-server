"""Add bounded Offer documents and export metadata; no employee grants or Offer decisions."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT,CONFIG,connect
BACKUP=ROOT/'.local/offer-document-migration.json'
def norm(v):return json.loads(json.dumps(v,ensure_ascii=False,default=str))
def main():
 p=argparse.ArgumentParser();m=p.add_mutually_exclusive_group();m.add_argument('--apply',action='store_true');m.add_argument('--rollback',action='store_true');args=p.parse_args();changes=[];base=int(time.time()*1000)*1000000
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor() as cur:
   cur.execute('select current_user,current_schema()');assert cur.fetchone()==('hr','hr')
   if args.apply:
    cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-documents'))")
    cur.execute((ROOT/'src/main/resources/db/offer_document_schema.sql').read_text())
   cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name in ('hr_offer_document_task','hr_offer_document_ticket') and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
   tables=dict(cur.fetchall())
   if args.apply:assert tables=={'hr_offer_document_task':7,'hr_offer_document_ticket':7}
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
   cur.execute("select pg_advisory_xact_lock(hashtext('hr-offer-document-metadata'))")
   def read(table,keys):
    cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),list(keys.values()));rows=cur.fetchall();assert len(rows)<2;return dict(rows[0]) if rows else None
   def upsert(table,row,keys):
    old=read(table,{k:row[k] for k in keys})
    if old and all(norm(old.get(k))==norm(v) for k,v in row.items()):return
    if not args.apply:changes.append({'table':table,'operation':'update' if old else 'insert'});return
    if old:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[old['id']]);rid=old['id']
    else:
     rid=base+len(changes)+1;row={'id':rid,**row};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),list(row.values()))
    changes.append({'table':table,'before':norm(old),'after':norm(read(table,{'id':rid}))})
   if args.rollback:
    saved=json.loads(BACKUP.read_text())['changes']
    for entry in saved:assert norm(read(entry['table'],{'id':entry['after']['id']}))==entry['after'],'Metadata changed; use forward repair'
    for entry in reversed(saved):
     if entry['before']:
      row={k:v for k,v in entry['before'].items() if k!='id'};cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),list(row.values())+[entry['before']['id']])
     else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])),[entry['after']['id']])
    print(json.dumps({'mode':'rollback-metadata','restored':len(saved),'historyPreserved':True}));return
   for model,ids in [('offer',['documentExport','documentStatus']),('candidatePortal',['offerDocumentExport','offerDocumentStatus'])]:
    for target in ids:
     upsert('zz_dataset',{'application_id':'hr','model_id':model,'dataset_id':target,'dataset_type':'bean','dataset_desc':'Offer文书 / '+target},['application_id','model_id','dataset_id'])
     if model=='offer':
      for button in ['preview','templateDetail']:
       upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'offerList','button_id':button,'model_id':model,'dataset_id':target},['application_id','menu_id','button_id','model_id','dataset_id'])
     else:
      if not read('zz_button',{'application_id':'hr','button_id':target}):upsert('zz_button',{'application_id':'hr','button_id':target,'button_name':'本人Offer文书','button_label':'本人Offer文书','button_event':target,'button_type':'primary','button_idx':1},['application_id','button_id'])
      upsert('zz_menu_button',{'application_id':'hr','menu_id':'candidatePortal','button_id':target,'label':'本人Offer文书','event':target,'type':'primary','seq':900,'display_position':0,'open_type':0,'op':0,'no_auth':1},['application_id','menu_id','button_id'])
      upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'candidatePortal','button_id':target,'model_id':model,'dataset_id':target},['application_id','menu_id','button_id','model_id','dataset_id'])
      upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'h5','menu_id':'candidatePortal','button_id':target},['tenant_id','application_id','client','menu_id','button_id'])
   if args.apply and changes:
    previous=json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else [];merged={(e['table'],e['after']['id']):e for e in previous}
    for entry in changes:
     key=entry['table'],entry['after']['id']
     if key in merged:merged[key]['after']=entry['after']
     else:merged[key]=entry
    BACKUP.parent.mkdir(exist_ok=True);BACKUP.write_text(json.dumps({'changes':list(merged.values()),'scope':'hr/zz documents only; no role grants, employee changes or notifications'},ensure_ascii=False,indent=2)+'\n');BACKUP.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','tables':tables,'metadataChanges':len(changes),'employeePermissionsUnchanged':True},ensure_ascii=False))
if __name__=='__main__':main()
