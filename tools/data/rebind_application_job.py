"""Explicitly rebind ONE application to its current categorized published job.

Dry run by default. Only job_version_id and snapshot.job change; application
stage, resume, policy and past AI calls stay intact. A same-stage event stores
the old job snapshot and version for audit/recovery. No applicant decisions.
"""
import argparse,json,time
from psycopg2.extras import RealDictCursor,Json
from tools.migrations.init_platform import CONFIG,connect

SCOPE=('zz','hr')
STATES={'waiting_first','first_manual_pending','waiting_second'}
REASON='按用户要求将当前投递绑定到最新有分类的已发布职位版本，修复历史无分类快照'

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--id',type=int,required=True)
    parser.add_argument('--expected-revision',type=int,required=True)
    parser.add_argument('--apply',action='store_true')
    args=parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone())=={'u':'hr','s':'hr'}
            cur.execute("select pg_advisory_xact_lock(hashtext('hr:zz:categories'))")
            cur.execute("select id,job_id,job_version_id,state,revision,snapshot->'job' as job_snapshot,md5((snapshot-'job')::text) as other_snapshot_hash from hr_application where tenant_id=%s and application_id=%s and id=%s and archived=false for update",SCOPE+(args.id,))
            app=cur.fetchone();assert app,'Application missing'
            assert app['revision']==args.expected_revision,'Application changed; reload before retry'
            assert app['state'] in STATES,'Only unscheduled active interview applications are supported'
            cur.execute("select j.published_version_id,v.version_no,v.snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=%s and j.application_id=%s and j.id=%s and j.archived=false and j.status='published' for update of j",SCOPE+(app['job_id'],))
            job=cur.fetchone();assert job,'Job has no current published version'
            category_id=int(job['snapshot'].get('categoryId') or 0);assert category_id>0,'Published version has no category'
            cur.execute("select c.id from hr_job_category c left join hr_job_category p on p.id=c.parent_id and p.tenant_id=c.tenant_id and p.application_id=c.application_id where c.tenant_id=%s and c.application_id=%s and c.id=%s and c.status='enabled' and (c.parent_id is null or p.status='enabled') and not exists (select 1 from hr_job_category child where child.tenant_id=c.tenant_id and child.application_id=c.application_id and child.parent_id=c.id and child.status='enabled')",SCOPE+(category_id,))
            assert cur.fetchone(),'Published category is disabled, missing or not a leaf'
            cur.execute("select (exists(select 1 from hr_ai_execution where tenant_id=%s and application_id=%s and application_record_id=%s and state in ('pending','running','retry_wait'))) or (exists(select 1 from hr_appointment where tenant_id=%s and application_id=%s and application_record_id=%s and (state='confirmed' or state='proposed' and expires_at>timezone('UTC',now())))) or (exists(select 1 from hr_schedule_proposal where tenant_id=%s and application_id=%s and application_record_id=%s and state in ('awaiting_interviewer','awaiting_candidate') and expires_at>timezone('UTC',now()))) as busy",(SCOPE+(args.id,))*3)
            assert not cur.fetchone()['busy'],'Application has active AI work or a live interview arrangement'
            changed=app['job_version_id']!=job['published_version_id'] or app['job_snapshot']!=job['snapshot']
            if args.apply and changed:
                # Capture old/new job data only. Resume contents never leave the database.
                payload={'oldJobVersionId':str(app['job_version_id']),'newJobVersionId':str(job['published_version_id']),'oldJob':app['job_snapshot'],'newJob':job['snapshot'],'oldRevision':app['revision'],'newRevision':app['revision']+1}
                cur.execute("update hr_application set job_version_id=%s,snapshot=jsonb_set(snapshot,'{job}',%s::jsonb,true),revision=revision+1,updater=0,updater_name='招聘维护任务',update_time=timezone('UTC',now()),actor_type='system' where tenant_id=%s and application_id=%s and id=%s and revision=%s and job_version_id=%s returning snapshot->'job'=%s::jsonb as job_matches,md5((snapshot-'job')::text)=%s as resume_and_policy_unchanged",(job['published_version_id'],Json(job['snapshot']))+SCOPE+(args.id,args.expected_revision,app['job_version_id'],Json(job['snapshot']),app['other_snapshot_hash']))
                verification=cur.fetchone();assert verification and all(verification.values()),'Update verification failed'
                eid=int(time.time()*1000000)*1000
                cur.execute("insert into hr_application_event(id,tenant_id,application_id,application_record_id,event_type,from_state,to_state,reason,payload,founder,founder_name,found_time,updater,updater_name,update_time,actor_type) values(%s,%s,%s,%s,'job_version_rebound',%s,%s,%s,%s,0,'招聘维护任务',timezone('UTC',now()),0,'招聘维护任务',timezone('UTC',now()),'system')",(eid,)+SCOPE+(args.id,app['state'],app['state'],REASON,Json(payload)))
            print(json.dumps({'mode':'apply' if args.apply else 'check','applicationId':str(args.id),'changed':changed,'fromVersionId':str(app['job_version_id']),'toVersionId':str(job['published_version_id']),'versionNo':job['version_no'],'categoryName':job['snapshot'].get('categoryName'),'state':app['state'],'revision':app['revision']+int(args.apply and changed)},ensure_ascii=False))

if __name__=='__main__':main()
