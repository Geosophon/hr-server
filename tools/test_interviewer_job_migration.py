"""Migration regression. Database writes are restricted to a disposable test schema."""
import os
import unittest
import uuid
from contextlib import closing

from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.migrations.interviewer_job_migration import initialize_scopes


@unittest.skipUnless(os.environ.get('HR_INTEGRATION') == 'true', 'Set HR_INTEGRATION=true for isolated schema regression')
class InterviewerJobMigrationTest(unittest.TestCase):
    def test_one_time_parent_expansion_and_manual_removal_survive_retry(self):
        schema = 'hr_job_scope_it_' + uuid.uuid4().hex
        with closing(connect(CONFIG['anyline']['datasource'])) as admin, admin:
            with admin.cursor() as cur:
                cur.execute(f'create schema {schema}')
                cur.execute(f'grant usage,create on schema {schema} to hr')
        try:
            with closing(connect(CONFIG['hr.bootstrap']['business'])) as db, db:
                with db.cursor() as cur:
                    cur.execute(f'set local search_path to {schema}')
                    # Minimal legacy input tables; all production DDL is exercised below.
                    cur.execute('create table hr_job(id bigint primary key,tenant_id text,application_id text,category_id bigint,archived boolean,status text)')
                    cur.execute('create table hr_job_category(id bigint,tenant_id text,application_id text,parent_id bigint,status text,unique(tenant_id,application_id,id))')
                    cur.execute('create table hr_application(id bigint,tenant_id text,application_id text,job_id bigint,snapshot jsonb,archived boolean,state text)')
                    cur.execute((ROOT / 'src/main/resources/db/interviewer_schema.sql').read_text())
                    cur.execute("insert into hr_job_category values(1,'zz','hr',null,'enabled'),(2,'zz','hr',1,'enabled'),(3,'zz','hr',null,'enabled')")
                    cur.execute("insert into hr_job(id,tenant_id,application_id,category_id,archived,status) values(10,'zz','hr',2,false,'published'),(11,'zz','hr',2,false,'closed'),(12,'zz','hr',3,false,'draft'),(13,'zz','hr',2,true,'closed')")
                    cur.execute("""insert into hr_interviewer(id,tenant_id,application_id,employee_id,employee_name,enabled,founder,founder_name,found_time,updater,updater_name,update_time,actor_type)
                        values(100,'zz','hr',100,'合成面试官',false,0,'test',now(),0,'test',now(),'system')""")
                    cur.execute("""insert into hr_interviewer_category(id,tenant_id,application_id,interviewer_id,category_id,founder,founder_name,found_time,updater,updater_name,update_time,actor_type)
                        values(200,'zz','hr',100,1,0,'test',now(),0,'test',now(),'system')""")
                    preview = initialize_scopes(cur)
                    self.assertEqual(2, preview['pendingCount'])
                    cur.execute('select count(*) from hr_interviewer_job')
                    self.assertEqual(0, cur.fetchone()[0], 'Preview must not write associations')
                    result = initialize_scopes(cur, True)
                    self.assertEqual({'10', '11'}, {row['jobId'] for row in result['inserted']})
                    cur.execute('select enabled from hr_interviewer where id=100')
                    self.assertFalse(cur.fetchone()[0], 'Migration must preserve disabled profiles')
                    cur.execute('update hr_interviewer_job set enabled=false where job_id=10')
                    cur.execute("insert into hr_job(id,tenant_id,application_id,category_id,archived,status) values(14,'zz','hr',2,false,'published')")
                    repeated = initialize_scopes(cur, True)
                    self.assertTrue(repeated['alreadyInitialized'])
                    self.assertEqual([], repeated['inserted'])
                    cur.execute('select job_id,enabled from hr_interviewer_job order by job_id')
                    self.assertEqual([(10, False), (11, True)], cur.fetchall(), 'Retry must neither restore removals nor inherit new jobs')
                    cur.execute('select count(*) from hr_interviewer_category')
                    self.assertEqual(1, cur.fetchone()[0])
                    # A separate tenant must fail closed on incompatible active application snapshots.
                    cur.execute("insert into hr_application values(900,'other','hr',20,'{\"job\":{\"categoryId\":\"1\"}}',false,'waiting_interview')")
                    cur.execute("insert into hr_job(id,tenant_id,application_id,category_id,archived,status) values(20,'other','hr',2,false,'published')")
                    with self.assertRaisesRegex(RuntimeError, 'snapshot categories differ'):
                        initialize_scopes(cur, True, 'other')
                    cur.execute("select count(*) from hr_interviewer_job_migration where tenant_id='other'")
                    self.assertEqual(0, cur.fetchone()[0])
        finally:
            with closing(connect(CONFIG['anyline']['datasource'])) as admin, admin:
                with admin.cursor() as cur:
                    cur.execute(f'drop schema {schema} cascade')
                    cur.execute('select count(*) from pg_namespace where nspname=%s', (schema,))
                    self.assertEqual(0, cur.fetchone()[0])


if __name__ == '__main__':
    unittest.main()
