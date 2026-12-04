"""Delete reviewed synthetic permission users, with exact snapshots and SQL recovery files."""
import argparse
import datetime
import json
import os
import re
from collections import Counter
from zoneinfo import ZoneInfo

from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

NAME = '合成权限测试（非真人）'
EXPECTED = {
    897628639161040896, 897628639655968768, 897628640301891584,
    897629017575342080, 897629018103824384, 897629018699415552,
    897630487532093440, 897630488043798528, 897630488568086528,
    897631892879785984, 897631893425045504, 897631893953527808,
    897632790511173632, 897632791102570496, 897632791614275584,
    897773550405476352, 897773550996873216, 897773551483412480,
}
TABLES = ['zz_user', 'zz_tenant_application_user', 'zz_user_role']


def save(path, content):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as stream:
        stream.write(content)
        stream.flush()
        os.fsync(stream.fileno())


def rows(cur, table):
    cur.execute(sql.SQL('select * from {} order by id').format(sql.Identifier(table)))
    return [dict(row) for row in cur.fetchall()]


def same_records(left, right):
    # Existing platform rows can share IDs; compare content and multiplicity independently of tie order.
    def canonical(records):
        return Counter(json.dumps(row, sort_keys=True, default=str) for row in records)
    return canonical(left) == canonical(right)


def restore_sql(cur, tables):
    statements = ['BEGIN;']
    for table, records in tables.items():
        for record in records:
            command = sql.SQL('insert into {} ({}) values ({})').format(
                sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, record)),
                sql.SQL(',').join(sql.Placeholder() for _ in record))
            values = tuple(Json(v) if isinstance(v, (dict, list)) else v for v in record.values())
            statements.append(cur.mogrify(command, values).decode('utf-8') + ';')
    return '\n'.join(statements + ['COMMIT;', ''])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    platform = connect(CONFIG['anyline']['datasource'])
    business = connect(CONFIG['hr.bootstrap']['business'])
    try:
        with platform.cursor(cursor_factory=RealDictCursor) as pc, business.cursor(cursor_factory=RealDictCursor) as bc:
            for cur, schema in ((pc, CONFIG["anyline"]["datasource"]["username"]), (bc, 'hr')):
                cur.execute('select current_user,current_schema()')
                assert tuple(cur.fetchone().values()) == (schema, schema)
                cur.execute("set local lock_timeout='10s'")
                cur.execute("set local statement_timeout='30s'")
            pc.execute('lock table zz_user,zz_tenant_application_user,zz_user_role in share row exclusive mode')
            bc.execute('lock table hr_employee_scope in share row exclusive mode')
            originals = {table: rows(pc, table) for table in TABLES}
            users = [r for r in originals['zz_user'] if r['name'] == NAME or str(r['code']).startswith('hr_synthetic_')]
            assert {r['id'] for r in users} == EXPECTED, 'Fixture set changed; review first'
            assert all(r['name'] == NAME and re.fullmatch(r'hr_synthetic_[0-9a-f]{8}[123]', r['code'])
                       and r['founder_name'] == '合成测试' and r['status'] == 0
                       and not r['is_sys'] and not r['mobile'] and not r['email'] for r in users)
            targets = {'zz_user': users}
            for table in TABLES[1:]:
                targets[table] = [r for r in originals[table] if r['user_id'] in EXPECTED]
                assert len(targets[table]) == 18
                assert all((r['tenant_id'], r['application_id']) == ('zz', 'hr') for r in targets[table])
            # Unexpected live identity, business references, or foreign keys stop deletion.
            for cur in (pc, bc):
                cur.execute("select table_name,column_name from information_schema.columns where table_schema=current_schema() and column_name in ('user_id','employee_id','participant_id','recipient_id','owner_id')")
                references = list(cur.fetchall())
                for ref in references:
                    if ref['table_name'] in ('zz_tenant_application_user', 'zz_user_role', 'hr_employee_scope'):
                        continue
                    cur.execute(sql.SQL('select count(*) from {} where {}=any(%s)').format(
                        sql.Identifier(ref['table_name']), sql.Identifier(ref['column_name'])), (list(EXPECTED),))
                    assert cur.fetchone()['count'] == 0, f'Unexpected reference: {ref}'
            pc.execute("select count(*) from pg_constraint where contype='f' and confrelid='zz_user'::regclass")
            assert pc.fetchone()['count'] == 0
            original_scopes = rows(bc, 'hr_employee_scope')
            scopes = [r for r in original_scopes if r['employee_id'] in EXPECTED]
            assert len(scopes) == 6
            assert all(not r['enabled'] and (r['tenant_id'], r['application_id']) == ('zz', 'hr') for r in scopes)
            counts = {table: len(records) for table, records in targets.items()}
            counts['hr_employee_scope'] = len(scopes)
            if not args.apply:
                print(json.dumps({'mode': 'check', 'deleteCounts': counts}, ensure_ascii=False))
                return
            stamp = datetime.datetime.now(ZoneInfo('Asia/Shanghai')).strftime('%Y%m%d-%H%M%S')
            directory = ROOT / '.local' / f'synthetic-permission-users-cleanup-{stamp}'
            directory.mkdir(mode=0o700)
            save(directory / 'backup.json', json.dumps({'reason': '用户要求删除全部合成权限测试用户',
                 'platform': targets, 'business': {'hr_employee_scope': scopes}}, ensure_ascii=False, indent=2, default=str) + '\n')
            save(directory / 'restore-platform.sql', restore_sql(pc, targets))
            recovery_business = restore_sql(bc, {'hr_employee_scope': scopes})
            save(directory / 'restore-business.sql', recovery_business)
            for table in reversed(TABLES):
                pc.execute(sql.SQL('delete from {} where id=any(%s)').format(sql.Identifier(table)),
                           ([r['id'] for r in targets[table]],))
                assert pc.rowcount == counts[table]
                assert same_records(rows(pc, table), [r for r in originals[table] if r not in targets[table]]), f'Unrelated {table} changed'
            bc.execute('delete from hr_employee_scope where id=any(%s)', ([r['id'] for r in scopes],))
            assert bc.rowcount == len(scopes)
            assert same_records(rows(bc, 'hr_employee_scope'), [r for r in original_scopes if r not in scopes])
            business.commit()
            try:
                platform.commit()
            except Exception:
                # Verify the platform commit outcome before restoring the earlier business commit.
                with platform.cursor() as cur:
                    cur.execute('select count(*) from zz_user where id=any(%s)', (list(EXPECTED),))
                    remaining = cur.fetchone()[0]
                if remaining == len(EXPECTED):
                    with business.cursor() as cur:
                        cur.execute(recovery_business)
                    business.commit()
                raise
            print(json.dumps({'mode': 'apply', 'deleted': counts, 'backup': str(directory)}, ensure_ascii=False))
    finally:
        platform.rollback()
        business.rollback()
        platform.close()
        business.close()


if __name__ == '__main__':
    main()
