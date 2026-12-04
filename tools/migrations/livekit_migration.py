"""Add LiveKit schema and menu/buttons; static Dataset bindings stay in resources/mappings."""
import argparse
import datetime
import json
from pathlib import Path
import time
from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import CONFIG, ROOT, connect
from tools.common.menu_structure import leaf_navigation

TABLES = ['hr_rtc_session', 'hr_rtc_participant', 'hr_rtc_presence', 'hr_rtc_capture_task', 'hr_rtc_transcription_job', 'hr_rtc_transcript_segment', 'hr_rtc_transcript_revision', 'hr_rtc_event']
OPERATIONS = {'saveNotes': '保存本人面试笔记','create': '准备系统视频面试', 'switchProvider': '切换会议渠道', 'prepare': '读取入会准备', 'status': '读取会议状态', 'joinToken': '参加视频面试', 'leave': '退出本人通话', 'admit': '允许候选人入场', 'remove': '移出候选人', 'end': '结束视频会议', 'transcripts': '查看实时文字', 'reviseTranscript': '修订文字', 'photos': '查看采集照片', 'photoTicket': '获取照片授权', 'search': '查询会议'}
CANDIDATE_OPERATIONS = ['prepare', 'status', 'wait', 'joinToken', 'leave', 'captureTasks', 'prepareCapture']


def cleanup_registration(source, apply):
    """Undo only this migration's redundant static Dataset registrations, by backed-up IDs."""
    records = json.loads(Path(source).read_text())
    tables = {'zz_menu_button_op': 51, 'zz_dataset': 22, 'zz_model': 2}
    selected = {table: [r for r in records if r['table'] == table] for table in tables}
    for table, expected in tables.items():
        if len(selected[table]) != expected:
            raise ValueError('Expected the original 200-row LiveKit migration backup')
        for record in selected[table]:
            after = record['after']
            if record['before'] is not None or after['application_id'] != 'hr' or after['model_id'] not in ('rtcMeeting', 'candidateRtc'):
                raise ValueError('Backup is not limited to new LiveKit registrations')
    changes, preserved = [], {}
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='90s'")
            if not apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            if apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-livekit-metadata'))")
            # Refuse cascades/set-null effects outside the exact backed-up rows.
            cur.execute("select count(*) as n from pg_constraint where confrelid=any(%s::regclass[]) and confdeltype in ('c','n','d')", (['{}.{}'.format(CONFIG["anyline"]["datasource"]["username"], t) for t in tables],))
            assert cur.fetchone()['n'] == 0, 'Unexpected cascading foreign key'
            for table in ('zz_menu', 'zz_button', 'zz_menu_button', 'zz_tenant_menu_button', 'zz_permission'):
                cur.execute(sql.SQL("select * from {} where application_id='hr' order by id").format(sql.Identifier(table)))
                preserved[table] = [dict(r) for r in cur.fetchall()]
            for table in tables:
                expected = {r['after']['id']: r['after'] for r in selected[table]}
                query = sql.SQL("select * from {} where application_id='hr' and model_id=any(%s) order by id" + (' for update' if apply else '')).format(sql.Identifier(table))
                cur.execute(query, (['rtcMeeting', 'candidateRtc'],))
                rows = [dict(r) for r in cur.fetchall()]
                for row in rows:
                    saved = expected.get(row['id'])
                    assert saved and all(row.get(k) == v for k, v in saved.items()), 'Registration changed since backup; refusing cleanup'
                    changes.append({'table': table, 'before': row, 'after': None})
            backup = None
            if apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / '.local' / ('livekit-registration-cleanup-' + stamp + '.json')
                # Save full rows before deleting, while still inside the transaction.
                with backup.open('x', encoding='utf-8') as output:
                    backup.chmod(0o600)
                    json.dump({'source': str(Path(source).resolve()), 'changes': changes, 'preserved': preserved}, output, ensure_ascii=False, default=str, indent=2)
                    output.write('\n')
                for table in tables:
                    ids = [r['before']['id'] for r in changes if r['table'] == table]
                    if ids:
                        cur.execute(sql.SQL('delete from {} where id=any(%s)').format(sql.Identifier(table)), (ids,))
                        assert cur.rowcount == len(ids)
                for table, before in preserved.items():
                    cur.execute(sql.SQL("select * from {} where application_id='hr' order by id").format(sql.Identifier(table)))
                    assert [dict(r) for r in cur.fetchall()] == before, 'Menu/button/permission changed; rolling back'
    print(json.dumps({'mode': 'cleanup-apply' if apply else 'cleanup-check', 'redundantRegistrations': len(changes), 'byTable': {t: sum(r['table'] == t for r in changes) for t in tables}, 'backup': str(backup) if backup else None, 'businessSchemaChanged': False, 'employeeGrantsChanged': False}, ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--cleanup-registration-backup', help='Original LiveKit migration backup; only undo its redundant model/Dataset/op rows')
    args = parser.parse_args()
    if args.cleanup_registration_backup:
        cleanup_registration(args.cleanup_registration_backup, args.apply)
        return
    changes = []
    base = int(time.time() * 1000) * 1000000
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        with db.cursor() as cur:
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='90s'")
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr')
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-livekit-schema'))")
            if args.apply:
                cur.execute((ROOT / 'src/main/resources/db/livekit_schema.sql').read_text())
            cur.execute("select table_name,count(*) from information_schema.columns where table_schema='hr' and table_name=any(%s) and column_name=any(%s) group by table_name", (TABLES, ['id', 'founder', 'founder_name', 'found_time', 'updater', 'updater_name', 'update_time']))
            present = dict(cur.fetchall())
            if args.apply:
                assert len(present) == len(TABLES) and all(v == 7 for v in present.values())
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='90s'")
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute('select current_user as u,current_schema() as s')
            assert dict(cur.fetchone()) == {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-livekit-metadata'))")
            sequence = 0

            def upsert(table, row, keys):
                nonlocal sequence
                where = sql.SQL(' and ').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in keys)
                cur.execute(sql.SQL('select * from {} where {}').format(sql.Identifier(table), where), [row[k] for k in keys])
                matches = cur.fetchall()
                assert len(matches) <= 1, 'Duplicate metadata'
                before = dict(matches[0]) if matches else None
                if before and all(before.get(k) == v for k, v in row.items()):
                    return
                after = None
                if args.apply:
                    if before:
                        cur.execute(sql.SQL('update {} set {} where id=%s').format(sql.Identifier(table), sql.SQL(',').join(sql.SQL('{}=%s').format(sql.Identifier(k)) for k in row)), list(row.values()) + [before['id']])
                        after = {**before, **row}
                    else:
                        sequence += 1
                        after = {'id': base + sequence, **row}
                        cur.execute(sql.SQL('insert into {} ({}) values ({})').format(sql.Identifier(table), sql.SQL(',').join(map(sql.Identifier, after)), sql.SQL(',').join(sql.Placeholder() for _ in after)), list(after.values()))
                changes.append({'table': table, 'before': before, 'after': after, 'key': {k: row[k] for k in keys}})

            # Dataset implementations and menu/button bindings load from code/resources.
            # Never duplicate them in zz_model, zz_dataset or zz_menu_button_op.
            upsert('zz_menu', {'application_id':'hr','client':'qw','menu_id':'meetingList','menu_name':'面试会议','router_name':'hr_meetingList','router_path':'/recruitment/meetings','component':'recruitment/meetings/index','busi_mode':0,'is_hidden':0,**leaf_navigation('meetingList')}, ['application_id','client','menu_id'])
            for operation,label in OPERATIONS.items():
                button='rtc'+operation[0].upper()+operation[1:]
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", (button,))
                if not cur.fetchone():
                    upsert('zz_button', {'application_id':'hr','button_id':button,'button_name':label,'button_label':label,'button_event':button,'button_icon':'VideoCamera','button_type':'primary','button_idx':10}, ['application_id','button_id'])
                for menu in ('appointmentList','interviewTaskList','meetingList'):
                    if operation=='search' and menu!='meetingList':
                        continue
                    upsert('zz_menu_button', {'application_id':'hr','menu_id':menu,'button_id':button,'label':label,'event':button,'icon':'VideoCamera','type':'primary','seq':200,'display_position':0,'open_type':0,'op':0,'no_auth':0,'link':0,'text':0}, ['application_id','menu_id','button_id'])
                    upsert('zz_tenant_menu_button', {'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':menu,'button_id':button}, ['tenant_id','application_id','client','menu_id','button_id'])
            upsert('zz_menu_button', {'application_id':'hr','menu_id':'meetingList','button_id':'search','label':'查询','event':'search','icon':'Search','type':'primary','seq':10,'display_position':1,'open_type':0,'op':0,'no_auth':0,'link':0,'text':0}, ['application_id','menu_id','button_id'])
            upsert('zz_tenant_menu_button', {'tenant_id':'zz','application_id':'hr','client':'qw','menu_id':'meetingList','button_id':'search'}, ['tenant_id','application_id','client','menu_id','button_id'])
            # Candidate endpoints remain protected by CandidateAuth, Origin, CSRF and object ownership.
            upsert('zz_menu', {'application_id':'hr','client':'h5','menu_id':'candidateRtc','menu_name':'本人视频面试','router_name':'candidateRtc','router_path':'/live-interview','component':'candidate/live-interview','busi_mode':0,'is_hidden':1}, ['application_id','client','menu_id'])
            for operation in CANDIDATE_OPERATIONS:
                cur.execute("select id from zz_button where application_id='hr' and button_id=%s", (operation,))
                if not cur.fetchone():
                    upsert('zz_button', {'application_id':'hr','button_id':operation,'button_name':operation,'button_label':operation,'button_event':operation,'button_icon':'VideoCamera','button_type':'primary','button_idx':10}, ['application_id','button_id'])
                upsert('zz_menu_button', {'application_id':'hr','menu_id':'candidateRtc','button_id':operation,'label':operation,'event':operation,'display_position':0,'open_type':0,'op':0,'no_auth':1,'link':0,'text':0}, ['application_id','menu_id','button_id'])
                upsert('zz_tenant_menu_button', {'tenant_id':'zz','application_id':'hr','client':'h5','menu_id':'candidateRtc','button_id':operation}, ['tenant_id','application_id','client','menu_id','button_id'])
            # Business grants and real employee assignments are intentionally not changed.
            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / '.local' / ('livekit-migration-' + stamp + '.json')
                backup.parent.mkdir(parents=True, exist_ok=True)
                backup.write_text(json.dumps(changes, ensure_ascii=False, default=str, indent=2) + '\n')
                backup.chmod(0o600)
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'tablesPresent': len(present), 'tablesToCreate': len(TABLES) - len(present), 'metadataChanges': len(changes), 'livekitEnabled': False, 'employeeGrantsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
