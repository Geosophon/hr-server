"""Register read-only Offer interview/resume datasets under existing detail/download buttons."""
import argparse
import json
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

SNAPSHOT = ROOT / '.local/offer-review-metadata.json'
DATASETS = [('interviewRecord', 'detail', 'Offer本次投递面试记录与评价'),
            ('resumeDownload', 'download', 'Offer本次投递简历原件短时授权')]


def norm(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply', action='store_true')
    mode.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            cur.execute('select pg_advisory_xact_lock(hashtext(%s))', ('hr-offer-review-metadata',))

            def read(table, keys):
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)), list(keys.values()))
                rows = cur.fetchall()
                assert len(rows) < 2, 'Duplicate metadata'
                return dict(rows[0]) if rows else None

            if args.rollback:
                saved = json.loads(SNAPSHOT.read_text())['changes']
                for entry in saved:
                    assert norm(read(entry['table'], {'id': entry['after']['id']})) == entry['after'], 'Metadata changed; review rollback conflict'
                op_ids = [entry['after']['id'] for entry in saved if entry['table'] == 'zz_menu_button_op']
                for entry in saved:
                    if entry['table'] == 'zz_dataset':
                        cur.execute("select id from zz_menu_button_op where d_application_id='hr' and model_id='offer' and dataset_id=%s", (entry['after']['dataset_id'],))
                        assert all(row['id'] in op_ids for row in cur.fetchall()), 'New dataset references prevent rollback'
                for entry in reversed(saved):
                    cur.execute(sql.SQL('delete from {} where id=%s').format(sql.Identifier(entry['table'])), (entry['after']['id'],))
                print(json.dumps({'mode': 'rollback', 'removedRows': len(saved), 'grantsChanged': False}))
                return

            def ensure(table, row, keys):
                old = read(table, {key: row[key] for key in keys})
                if old:
                    if table == 'zz_dataset':
                        assert old['dataset_type'] == 'bean', 'Existing dataset type conflicts'
                    return
                if args.apply:
                    row = {'id': base + len(changes) + 1, **row}
                    cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, row)), sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
                    changes.append({'table': table, 'after': norm(read(table, {'id': row['id']}))})
                else:
                    changes.append({'table': table, 'keys': {key: row[key] for key in keys}})

            for dataset, button, description in DATASETS:
                assert read('zz_menu_button', {'application_id': 'hr', 'menu_id': 'offerList', 'button_id': button}), 'Offer button missing'
                ensure('zz_dataset', {'application_id': 'hr', 'model_id': 'offer', 'dataset_id': dataset, 'dataset_type': 'bean', 'dataset_desc': description}, ['application_id', 'model_id', 'dataset_id'])
                ensure('zz_menu_button_op', {'application_id': 'hr', 'd_application_id': 'hr', 'menu_id': 'offerList', 'button_id': button, 'model_id': 'offer', 'dataset_id': dataset}, ['application_id', 'menu_id', 'button_id', 'd_application_id', 'model_id', 'dataset_id'])
            if args.apply and changes:
                old = json.loads(SNAPSHOT.read_text())['changes'] if SNAPSHOT.exists() else []
                old = [entry for entry in old if read(entry['table'], {'id': entry['after']['id']}) is not None]
                SNAPSHOT.parent.mkdir(exist_ok=True)
                temporary = SNAPSHOT.with_suffix('.tmp')
                temporary.write_text(json.dumps({'changes': old + changes}, ensure_ascii=False, indent=2) + '\n')
                temporary.chmod(0o600)
                temporary.replace(SNAPSHOT)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'metadataChanges': len(changes), 'grantsChanged': False, 'businessRowsChanged': False}))


if __name__ == '__main__':
    main()
