"""Register the candidate authentication method discovery endpoint; preserve existing business data and permissions."""
import argparse,json,time
from psycopg2 import sql
from tools.migrations.init_platform import CONFIG,connect

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
    pending=[];base=int(time.time()*1000)*1000000
    rows=[
        ('zz_dataset',{'application_id':'hr','model_id':'candidateAuth','dataset_id':'methods','dataset_type':'bean','dataset_desc':'候选身份验证方式'},['application_id','model_id','dataset_id']),
        ('zz_menu_button',{'application_id':'hr','menu_id':'candidateAuth','button_id':'methods','label':'methods','event':'methods','seq':10,'display_position':0,'open_type':0,'no_auth':0},['application_id','menu_id','button_id']),
        ('zz_menu_button_op',{'application_id':'hr','d_application_id':'hr','menu_id':'candidateAuth','button_id':'methods','model_id':'candidateAuth','dataset_id':'methods'},['application_id','menu_id','button_id','model_id','dataset_id']),
        ('zz_tenant_menu_button',{'tenant_id':'zz','application_id':'hr','client':'h5','menu_id':'candidateAuth','button_id':'methods'},['tenant_id','application_id','client','menu_id','button_id']),
    ]
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()');assert cur.fetchone()==(CONFIG["anyline"]["datasource"]["username"],CONFIG["anyline"]["datasource"]["username"])
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr-candidate-auth-method-metadata',))
            for index,(table,row,keys) in enumerate(rows):
                cur.execute(sql.SQL('select id from {} where {}').format(sql.Identifier(table),sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)),[row[k] for k in keys])
                existing=cur.fetchall();assert len(existing)<=1
                if existing:continue
                pending.append(table)
                if args.apply:
                    value={'id':base+index,**row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table),sql.SQL(',').join(map(sql.Identifier,value)),sql.SQL(',').join(sql.Placeholder() for _ in value)),list(value.values()))
    print(json.dumps({'mode':'apply' if args.apply else 'check','registered' if args.apply else 'pending':pending},ensure_ascii=False))
if __name__=='__main__':main()
