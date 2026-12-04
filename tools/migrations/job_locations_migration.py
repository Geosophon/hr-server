"""Add structured job locations using the platform's existing region dictionary.

Unambiguous existing city names migrate without inventing counties. Text is retained.
Rollback restores location selections only if no subsequent edit has occurred;
the additive schema stays in place for forward compatibility.
"""
import argparse
import json
import re
import time
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

BACKUP = ROOT / '.local/job-locations-migration.json'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--rollback', action='store_true')
    args = parser.parse_args()
    assert not (args.apply and args.rollback)
    if args.rollback:
        saved = json.loads(BACKUP.read_text())
        with connect(CONFIG['hr.bootstrap']['business']) as db:
            with db.cursor(cursor_factory=RealDictCursor) as cur:
                for row in saved['jobs']:
                    cur.execute("select revision,location_regions from hr_job where id=%s and tenant_id='zz' and application_id='hr' for update", (row['id'],))
                    now = cur.fetchone()
                    assert now['revision'] == row['revision'] + 1 and now['location_regions'] == row['after'], 'Job changed since migration'
                for row in saved['jobs']:
                    cur.execute("update hr_job set location_regions=%s,revision=%s where id=%s and tenant_id='zz' and application_id='hr'", (row['before'], row['revision'], row['id']))
        print(json.dumps({'restoredJobs': len(saved['jobs']), 'schemaRetained': True}))
        return
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("select distinct trim(code) as code,name,trim(parent_code) as parent_code,level from zz_region where level in ('1','2','3') order by code")
            regions = cur.fetchall()
            provinces = {r['code']: r for r in regions if r['level'] == '1'}
            city_matches = {}
            for city in (r for r in regions if r['level'] == '2'):
                province = provinces.get(city['parent_code'])
                if not province:
                    continue
                label = province['name'] if city['name'] == '市辖区' else city['name']
                for alias in {label, label.removesuffix('市')}:
                    city_matches.setdefault(alias, []).append(city)
            if args.apply:
                base = int(time.time() * 1000) * 1000000
                cur.execute("insert into zz_dataset (id,application_id,model_id,dataset_id,dataset_type,dataset_desc) select %s,'hr','job','regions','bean','职位省市县地区字典' where not exists(select 1 from zz_dataset where application_id='hr' and model_id='job' and dataset_id='regions')", (base + 1,))
                cur.execute("insert into zz_menu_button_op (id,application_id,d_application_id,menu_id,button_id,model_id,dataset_id) select %s,'hr','hr','jobList','search','job','regions' where not exists(select 1 from zz_menu_button_op where application_id='hr' and menu_id='jobList' and button_id='search' and model_id='job' and dataset_id='regions')", (base + 2,))
    changes = []
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-job-locations'))")
            if args.apply:
                assert not BACKUP.exists(), 'Preserve existing backup'
                cur.execute("alter table hr_job add column if not exists location_regions text not null default '[]'")
                cur.execute('alter table hr_job alter column location type varchar(1000)')
            cur.execute("select id,location,revision from hr_job where tenant_id='zz' and application_id='hr' and archived=false for update")
            for row in cur.fetchall():
                tokens = [s.strip().removesuffix('总部') for s in re.split('[、，,；;]', row['location'])]
                matches = [city_matches.get(token, []) for token in tokens]
                if not tokens or any(len(value) != 1 for value in matches):
                    continue
                groups = {}
                for value in matches:
                    city = value[0]
                    group = groups.setdefault(city['parent_code'], {'provinceCode': city['parent_code'], 'cityCodes': [], 'countyCodes': []})
                    if city['code'] not in group['cityCodes']:
                        group['cityCodes'].append(city['code'])
                after = json.dumps(list(groups.values()), ensure_ascii=False, separators=(',', ':'))
                if args.apply:
                    cur.execute("select location_regions from hr_job where id=%s", (row['id'],))
                    before = cur.fetchone()['location_regions']
                    if before != '[]':
                        continue
                    cur.execute("update hr_job set location_regions=%s,revision=revision+1 where id=%s and tenant_id='zz' and application_id='hr'", (after, row['id']))
                    changes.append(dict(row) | {'before': before, 'after': after})
                else:
                    changes.append(dict(row))
            if args.apply:
                BACKUP.write_text(json.dumps({'jobs': changes}, ensure_ascii=False, indent=2, default=str) + '\n')
                BACKUP.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'existingLocationsMigrated': len(changes), 'countySelectionsInvented': 0, 'originalLocationTextPreserved': True}))


if __name__ == '__main__':
    main()
