"""Only regroup hr/qw menus. Preserve routes, IDs, buttons and role grants."""
import argparse, json, time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import PARENTS, LABELS, leaf_navigation, register_groups

SNAPSHOT = ROOT / '.local/navigation-migration.json'
def norm(x): return json.loads(json.dumps(x, default=str, ensure_ascii=False))

def main():
 parser = argparse.ArgumentParser()
 parser.add_argument('--apply', action='store_true')
 parser.add_argument('--rollback', action='store_true')
 args = parser.parse_args()
 if args.apply and args.rollback: parser.error('Choose one operation')
 changes = []
 with connect(CONFIG['anyline']['datasource']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user as u,current_schema() as s')
   assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-navigation',))
   def read(keys):
    cur.execute(sql.SQL('select * from zz_menu where {}').format(sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), tuple(keys.values()))
    rows = cur.fetchall(); assert len(rows) <= 1, 'Duplicate menu'
    return dict(rows[0]) if rows else None
   def upsert(table, row, keys):
    assert table == 'zz_menu' and row['application_id'] == 'hr' and row['client'] == 'qw'
    before = read({k: row[k] for k in keys})
    if before and all(norm(before.get(k)) == norm(v) for k, v in row.items()): return
    if args.apply:
     if before:
      cur.execute(sql.SQL('update zz_menu set {} where id=%s').format(sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [before['id']])
     else:
      row = {'id': int(time.time()*1000)*1000000 + len(changes)+1, **row}
      cur.execute(sql.SQL('insert into zz_menu ({}) values ({})').format(sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
     after = read({'id': before['id'] if before else row['id']})
     changes.append({'before': norm(before), 'after': norm(after)})
    else: changes.append({'menuId': row['menu_id'], 'operation': 'update' if before else 'insert'})
   if args.rollback:
    entries = json.loads(SNAPSHOT.read_text())['changes']
    for entry in entries:
     assert norm(read({'id': entry['after']['id']})) == entry['after'], 'Rollback conflict'
    for entry in reversed(entries):
     if entry['before']:
      row = {k: v for k,v in entry['before'].items() if k != 'id'}
      cur.execute(sql.SQL('update zz_menu set {} where id=%s').format(sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values())+[entry['after']['id']])
     else:
      cur.execute("select count(*) as n from zz_menu where application_id='hr' and client='qw' and parent_menu_id=%s", (entry['after']['menu_id'],))
      assert cur.fetchone()['n'] == 0, 'New child menus prevent rollback'
      cur.execute('delete from zz_menu where id=%s', (entry['after']['id'],))
    print(json.dumps({'mode':'rollback','restoredMenus':len(entries)}));return
   cur.execute("select menu_id from zz_menu where application_id='hr' and client='qw'")
   codes = {r['menu_id'] for r in cur.fetchall()} & PARENTS.keys()
   register_groups(upsert, sorted(codes))
   for code in sorted(codes):
    row = {'application_id':'hr','client':'qw','menu_id':code,**leaf_navigation(code)}
    if code in LABELS: row['menu_name'] = LABELS[code]
    upsert('zz_menu', row, ['application_id','client','menu_id'])
   if args.apply and changes:
    old = json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
    merged = {x['after']['id']:x for x in old}
    for x in changes:
     key=x['after']['id']
     if key in merged: merged[key]['after']=x['after']
     else: merged[key]=x
    SNAPSHOT.parent.mkdir(exist_ok=True)
    SNAPSHOT.write_text(json.dumps({'scope':'hr/qw navigation only','changes':list(merged.values())},ensure_ascii=False,indent=2)+'\n')
    SNAPSHOT.chmod(0o600)
 print(json.dumps({'mode':'apply' if args.apply else 'check','changedMenus':len(changes)}))
if __name__ == '__main__': main()
