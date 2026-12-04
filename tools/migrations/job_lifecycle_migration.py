"""Register guarded job deletion and rename withdrawal; no role grants or job data changes."""
import argparse,json,time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor,Json
from tools.migrations.init_platform import ROOT,CONFIG,connect

BACKUP=ROOT/'.local/job-lifecycle-metadata.json'
def norm(value):return json.loads(json.dumps(value,ensure_ascii=False,default=str))
def main():
    parser=argparse.ArgumentParser();modes=parser.add_mutually_exclusive_group();modes.add_argument('--apply',action='store_true');modes.add_argument('--rollback',action='store_true');args=parser.parse_args()
    changes=[];base=int(time.time()*1000)*1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s');assert dict(cur.fetchone())=={'u':CONFIG["anyline"]["datasource"]["username"],'s':CONFIG["anyline"]["datasource"]["username"]}
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-job-lifecycle-metadata'))")
            def read(table,keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),list(keys.values()))
                rows=cur.fetchall();assert len(rows)<2;return dict(rows[0]) if rows else None
            def values(row):return [Json(v) if isinstance(v,(dict,list)) else v for v in row.values()]
            def upsert(table,row,keys):
                before=read(table,{k:row[k] for k in keys})
                if before and all(norm(before.get(k))==norm(v) for k,v in row.items()):return
                if args.apply:
                    if before:cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),values(row)+[before['id']])
                    else:
                        row={'id':base+len(changes)+1,**row};cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,row)),sql.SQL(',').join(sql.Placeholder() for _ in row)),values(row))
                    changes.append({'table':table,'before':norm(before),'after':norm(read(table,{'id':before['id'] if before else row['id']}))})
                else:changes.append({'table':table})
            if args.rollback:
                saved=json.loads(BACKUP.read_text())['changes']
                for entry in saved:assert norm(read(entry['table'],{'id':entry['after']['id']}))==entry['after'],'Metadata changed; review rollback conflict'
                for entry in reversed(saved):
                    if entry['before']:
                        row={k:v for k,v in entry['before'].items() if k!='id'};cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(entry['table']),sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)),values(row)+[entry['before']['id']])
                    else:cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])),[entry['after']['id']])
                print(json.dumps({'mode':'rollback','restoredRows':len(saved),'jobDataUnchanged':True}));return
            assert read('zz_menu_button',{'application_id':'hr','menu_id':'jobList','button_id':'close'})
            upsert('zz_menu_button',{'application_id':'hr','menu_id':'jobList','button_id':'close','label':'撤销'},['application_id','menu_id','button_id'])
            upsert('zz_dataset',{'application_id':'hr','model_id':'job','dataset_id':'delete','dataset_type':'bean','dataset_desc':'职位删除（归档）'},['application_id','model_id','dataset_id'])
            if not read('zz_button',{'application_id':'hr','button_id':'delete'}):upsert('zz_button',{'application_id':'hr','button_id':'delete','button_name':'删除','button_label':'删除','button_event':'delete','button_icon':'Delete','button_type':'primary','button_idx':9},['application_id','button_id'])
            upsert('zz_menu_button',{'application_id':'hr','menu_id':'jobList','button_id':'delete','label':'删除','event':'delete','icon':'Delete','type':'primary','seq':75,'display_position':2,'open_type':0,'op':0,'no_auth':0,'link':1,'text':1},['application_id','menu_id','button_id'])
            upsert('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'jobList','button_id':'delete','model_id':'job','dataset_id':'delete'},['application_id','menu_id','button_id','model_id','dataset_id'])
            upsert('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':'jobList','button_id':'delete'},['tenant_id','application_id','client','menu_id','button_id'])
            if args.apply and changes:
                saved=json.loads(BACKUP.read_text())['changes'] if BACKUP.exists() else [];merged={(r['table'],r['after']['id']):r for r in saved}
                for entry in changes:
                    key=(entry['table'],entry['after']['id'])
                    if key in merged:merged[key]['after']=entry['after']
                    else:merged[key]=entry
                BACKUP.write_text(json.dumps({'changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n');BACKUP.chmod(0o600)
            print(json.dumps({'mode':'apply' if args.apply else 'check','metadataChanges':len(changes),'jobDataUnchanged':True,'existingRoleGrantsUnchanged':True}))

if __name__=='__main__':main()
