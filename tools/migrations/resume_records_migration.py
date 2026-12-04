"""Add nine resume category columns and eleven independent facts without deleting history.

Backfill only original parsed output, leaving previously confirmed versions and
their snapshots untouched. Rollback resets new columns to the recorded values;
additive columns remain for compatibility. No models or notifications are called.
"""
import argparse
import hashlib
import json
import re
from decimal import Decimal
from psycopg2 import sql
from psycopg2.extras import Json, RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect

PARTS = {'baseInfo':'base_info','jobIntent':'job_intent','education':'education_history','workExperience':'work_history','projects':'projects','skills':'skills','certificates':'certificates','supplementary':'supplementary','otherInfo':'other_info'}
FACTS = ['resume_name','gender','resume_phone','education_level','school','major','work_experience','target_job','intended_location','salary_min','salary_max','salary_unit','resume_reviewed']
BACKUP = ROOT / '.local/resume-records-migration.json'


def normalized(value):
    return json.loads(json.dumps(value, ensure_ascii=False, default=str))


def values(document):
    def pick(row, *keys):
        for key in keys:
            value = row.get(key)
            if isinstance(value, list):
                value = '、'.join(v for v in value if isinstance(v,str))
            if isinstance(value, (str,int,float)) and str(value).strip():
                return str(value).strip()
        return ''
    rank={'doctor':6,'博士':6,'博士研究生':6,'master':5,'硕士':5,'硕士研究生':5,'bachelor':4,'本科':4,'大学本科':4,'学士':4,'college':3,'大专':3,'专科':3}
    base=document.get('baseInfo',{});intent=document.get('jobIntent',{});education=document.get('education',[])
    top=max(education,key=lambda r:rank.get(pick(r,'degree','education','educationLevel','qualification').lower(),0)) if education else {}
    expectation=pick(intent,'salaryExpectation','expectedSalary','salary')
    match=re.search(r'(\d+(?:\.\d+)?)\s*(k|千|w|万)?\s*[-~～至到—–]\s*(\d+(?:\.\d+)?)\s*(k|千|w|万)?',expectation,re.I)
    def amount(value,unit=''):
        m=re.fullmatch(r'\s*(\d+(?:\.\d+)?)\s*(k|千|w|万)?\s*(?:元)?\s*',str(value or ''),re.I)
        if not m:return None
        suffix=(m[2] or unit).lower();n=Decimal(m[1])*(1000 if suffix in ('k','千') else 10000 if suffix in ('w','万') else 1)
        return n if n<=Decimal('999999999999.99') and n.normalize().as_tuple().exponent>=-2 else None
    low=amount(pick(intent,'salaryMin','minSalary','salaryLower'))
    high=amount(pick(intent,'salaryMax','maxSalary','salaryUpper'))
    if match:
        if low is None:low=amount(match[1]+(match[2] or ''),match[4] or '')
        if high is None:high=amount(match[3]+(match[4] or ''),match[2] or '')
    experience=pick(base,'experience','workExperience','workingExperience','workYears','experienceYears','yearsOfExperience','workExperienceYears')
    if not experience:
        experience='；'.join(' / '.join(v for v in [pick(r,'company','organization','employer'),pick(r,'position','title','role'),'—'.join(v for v in [pick(r,'startDate','startTime'),pick(r,'endDate','endTime')] if v)] if v) for r in document.get('workExperience',[])).strip('； ')
    data={column:document.get(key,{} if key in ('baseInfo','jobIntent','supplementary','otherInfo') else []) for key,column in PARTS.items()}
    data.update(resume_name=pick(base,'name'),gender=pick(base,'gender','sex'),resume_phone=pick(base,'phone','mobile','telephone'),education_level=pick(top,'degree','education','educationLevel','qualification'),school=pick(top,'school','university','institution'),major=pick(top,'major','fieldOfStudy','specialization'),work_experience=experience,target_job=pick(intent,'targetJob','position','job','desiredPosition','jobTitle','targetPosition','expectedPosition','expectedJob'),intended_location=pick(intent,'location','preferredLocation','locations','city','desiredLocation','expectedLocation','workLocation'),salary_min=low,salary_max=high,salary_unit=pick(intent,'salaryUnit','salaryPeriod','payPeriod') or ('年' if '年' in expectation else '月' if '月' in expectation else ''),resume_reviewed=False)
    return data


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--apply',action='store_true');parser.add_argument('--rollback',action='store_true');args=parser.parse_args();assert not(args.apply and args.rollback)
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("select pg_advisory_xact_lock(hashtext('hr-resume-records-schema'))")
            columns=list(PARTS.values())+FACTS
            def row(record_id):
                cur.execute(sql.SQL("select {} from hr_resume_parse where tenant_id='zz' and application_id='hr' and id=%s for update").format(sql.SQL(',').join(map(sql.Identifier,columns))), (record_id,));return dict(cur.fetchone())
            def update(record_id,data):
                cur.execute(sql.SQL("update hr_resume_parse set {} where tenant_id='zz' and application_id='hr' and id=%s").format(sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in data)),[Json(v) if k in PARTS.values() else v for k,v in data.items()]+[record_id])
            if args.rollback:
                saved=json.loads(BACKUP.read_text())
                for entry in saved['backfill']:assert normalized(row(entry['id']))==entry['after'],'Backfill changed; manual review required'
                for entry in saved['backfill']:update(entry['id'],entry['before'])
                print(json.dumps({'restoredBackfills':len(saved['backfill']),'schemaRetained':True}));return
            if args.apply:
                assert not BACKUP.exists(),'Do not replace previous migration backup'
                cur.execute((ROOT/'src/main/resources/db/resume_records_schema.sql').read_text())
            cur.execute("select id,output from hr_resume_parse where tenant_id='zz' and application_id='hr' and output ? 'baseInfo' order by id for update")
            records=cur.fetchall();changes=[]
            if args.apply:
                for record in records:
                    before=row(record['id'])
                    if before['base_info']:continue
                    update(record['id'],values(record['output']));changes.append({'id':record['id'],'before':normalized(before),'after':normalized(row(record['id']))})
                BACKUP.write_text(json.dumps({'backfill':changes,'ddlSha256':hashlib.sha256((ROOT/'src/main/resources/db/resume_records_schema.sql').read_bytes()).hexdigest()},ensure_ascii=False,indent=2)+'\n');BACKUP.chmod(0o600)
            print(json.dumps({'mode':'apply' if args.apply else 'check','tablesExtended':2 if args.apply else 0,'nineCategoryFields':9,'independentRequestedFields':11,'parsedRecordsBackfilled':len(changes),'confirmedVersionsUnchanged':True}))


if __name__=='__main__':main()
