"""Remove the six reviewed zz/hr interviewer fixtures and their synthetic scheduling dependencies."""
import argparse
import datetime
import json
import os
from pathlib import Path
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

SCOPE=('zz','hr')
FIXTURES={
 897505727020072960:'root合成偏好（已停用）',
 897628681376710656:'合成权限测试（非真人）',
 897629059245752320:'合成权限测试（非真人）',
 897631939679830016:'合成权限测试（非真人）',
 897632837319606272:'合成权限测试（非真人）',
 897773610719567872:'合成权限测试（非真人）',
}
TABLES=['hr_interviewer','hr_interviewer_category','hr_interviewer_availability','hr_interviewer_exception',
 'hr_schedule_proposal','hr_schedule_option','hr_appointment','hr_appointment_participant',
 'hr_evaluation','hr_notification_task','hr_calendar_sync']

def main():
 parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');args=parser.parse_args()
 with connect(CONFIG['hr.bootstrap']['business']) as db:
  with db.cursor(cursor_factory=RealDictCursor) as cur:
   cur.execute('select current_user,current_schema()');assert tuple(cur.fetchone().values())==('hr','hr')
   cur.execute('set local lock_timeout to \'10s\'')
   cur.execute('select pg_advisory_xact_lock(hashtext(%s))',('hr:zz:interviewers',))
   cur.execute(sql.SQL('lock table {} in share row exclusive mode').format(sql.SQL(',').join(map(sql.Identifier,TABLES))))
   def rows(table,where='true',params=()):
    cur.execute(sql.SQL('select * from {} where tenant_id=%s and application_id=%s and ').format(sql.Identifier(table))+sql.SQL(where),SCOPE+tuple(params))
    return [dict(r) for r in cur.fetchall()]
   allrows={table:rows(table) for table in TABLES}
   fixtures=[r for r in allrows['hr_interviewer'] if r['id'] in FIXTURES]
   assert len(fixtures)==6,'Fixture set changed; review before cleanup'
   assert all(not r['enabled'] and r['employee_name']==FIXTURES[r['id']] for r in fixtures)
   untouched=[r for r in allrows['hr_interviewer'] if r['id'] not in FIXTURES]
   assert len(untouched)==1 and untouched[0]['employee_name']=='刘辉','Unexpected ordinary interviewer roster'
   employees={r['employee_id'] for r in fixtures}
   proposals={r['id'] for r in allrows['hr_schedule_proposal'] if r['interviewer_id'] in FIXTURES}
   appointments={r['id'] for r in allrows['hr_appointment'] if r.get('interviewer_id') in FIXTURES}
   appointments.update(r['appointment_id'] for r in allrows['hr_appointment_participant'] if r['kind']=='employee' and r['participant_id'] in employees)
   while True:
    previous=(len(proposals),len(appointments))
    proposals.update(r['id'] for r in allrows['hr_schedule_proposal'] if r.get('parent_appointment_id') in appointments or r.get('final_appointment_id') in appointments)
    appointments.update(r['id'] for r in allrows['hr_appointment'] if r.get('proposal_id') in proposals or r.get('parent_appointment_id') in appointments)
    if previous==(len(proposals),len(appointments)):break
   targets={table:[] for table in TABLES}
   for table,records in allrows.items():
    for r in records:
     match=(r['id'] in FIXTURES if table=='hr_interviewer' else
      r['id'] in proposals if table=='hr_schedule_proposal' else
      r['id'] in appointments if table=='hr_appointment' else
      r.get('interviewer_id') in FIXTURES if table.startswith('hr_interviewer_') else
      r.get('proposal_id') in proposals or r.get('appointment_id') in appointments)
     if match:targets[table].append(r)
   application_ids={r['application_record_id'] for table in ('hr_schedule_proposal','hr_appointment') for r in targets[table]}
   applications=rows('hr_application','id=any(%s)',(list(application_ids),))
   assert len(applications)==len(application_ids)
   for r in applications:
    title=r['snapshot'].get('job',{}).get('title','')
    assert r['archived'] and '合成' in title and ('非真实招聘' in title or '非招聘' in title),f'Not an archived synthetic application: {r["id"]}'
   assert all(r['state'] in ('cancelled','completed','replaced','no_show') for r in targets['hr_appointment']),'Active appointment found'
   assert all(r['state'] in ('cancelled','booked','expired','declined') for r in targets['hr_schedule_proposal']),'Active proposal found'
   assert not any(r['state']=='running' for table in ('hr_notification_task','hr_calendar_sync') for r in targets[table]),'Worker is handling a target record'
   assert all(r['interviewer_id'] in FIXTURES for r in targets['hr_schedule_proposal']),'Another interviewer is involved'
   counts={table:len(records) for table,records in targets.items()}
   if not args.apply:
    db.rollback();print(json.dumps({'mode':'check','deleteCounts':counts,'retainedInterviewer':'刘辉','syntheticApplicationsChecked':len(applications)},ensure_ascii=False));return
   stamp=datetime.datetime.now().strftime('%Y%m%d-%H%M%S')
   backup=ROOT/'.local'/f'test-interviewers-cleanup-{stamp}.json'
   payload={'scope':SCOPE,'reason':'用户要求清除全部测试面试官记录','tables':targets,'applicationEvidence':applications,'retainedInterviewers':untouched}
   descriptor=os.open(backup,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
   with os.fdopen(descriptor,'w') as f:
    json.dump(payload,f,ensure_ascii=False,indent=2,default=str);f.write('\n');f.flush();os.fsync(f.fileno())
   # Break only the circular references inside the backed-up deletion set.
   cur.execute('update hr_schedule_proposal set parent_appointment_id=null,final_appointment_id=null,chosen_option_id=null where tenant_id=%s and application_id=%s and id=any(%s)',SCOPE+(list(proposals),))
   cur.execute('update hr_appointment set proposal_id=null,parent_appointment_id=null where tenant_id=%s and application_id=%s and id=any(%s)',SCOPE+(list(appointments),))
   order=['hr_notification_task','hr_calendar_sync','hr_evaluation','hr_appointment_participant','hr_schedule_option','hr_appointment','hr_schedule_proposal','hr_interviewer_category','hr_interviewer_availability','hr_interviewer_exception','hr_interviewer']
   for table in order:
    ids=[r['id'] for r in targets[table]]
    cur.execute(sql.SQL('delete from {} where tenant_id=%s and application_id=%s and id=any(%s)').format(sql.Identifier(table)),SCOPE+(ids,))
    assert cur.rowcount==counts[table],f'Concurrent change in {table}'
   assert rows('hr_interviewer')==untouched,'Ordinary interviewer changed'
   for table in ('hr_interviewer_category','hr_interviewer_availability','hr_interviewer_exception'):
    assert rows(table)==[r for r in allrows[table] if r not in targets[table]],f'Unrelated preferences changed in {table}'
   print(json.dumps({'mode':'apply','deleted':counts,'backup':str(backup),'remainingInterviewers':len(untouched)},ensure_ascii=False))

if __name__=='__main__':main()
