"""Grant LiveKit capabilities to roles that already manage or confirm interviews."""
import argparse
import datetime
import json
import time
from collections import Counter

from psycopg2 import sql
from psycopg2.extras import RealDictCursor
from tools.migrations.init_platform import ROOT, CONFIG, connect

KEYS = ('tenant_id', 'application_id', 'role_id', 'menu_id', 'button_id')
PARTICIPATE = (
    'rtcSaveNotes', 'rtcPrepare', 'rtcStatus', 'rtcJoinToken', 'rtcLeave',
    'rtcTranscripts', 'rtcReviseTranscript', 'rtcPhotos', 'rtcPhotoTicket',
    'rtcAdmit', 'rtcRemove', 'rtcEnd',
)
MANAGE = ('rtcCreate', 'rtcSwitchProvider') + PARTICIPATE


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    changes, backup = [], None
    with connect(CONFIG['anyline']['datasource']) as db:
        with db.cursor(cursor_factory=RealDictCursor) as cur:
            if not args.apply:
                cur.execute('set transaction read only')
            cur.execute("set local lock_timeout='5s'")
            cur.execute("set local statement_timeout='30s'")
            cur.execute('select current_user as u,current_schema() as s')
            if dict(cur.fetchone()) != {'u': CONFIG["anyline"]["datasource"]["username"], 's': CONFIG["anyline"]["datasource"]["username"]}:
                raise RuntimeError('Unexpected platform database identity')
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-livekit-permissions'))")

            cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' order by id")
            before = [dict(row) for row in cur.fetchall()]
            counts = Counter(tuple(row[key] for key in KEYS) for row in before)
            desired = {}
            for source_menu, source_button, targets in (
                ('appointmentList', 'autoMeeting', {
                    'appointmentList': MANAGE,
                    'meetingList': MANAGE + ('rtcSearch', 'search'),
                }),
                ('interviewTaskList', 'confirmSlots', {'interviewTaskList': PARTICIPATE}),
            ):
                sources = [row for row in before if row['menu_id'] == source_menu
                           and row['button_id'] == source_button]
                if not sources:
                    raise RuntimeError('Missing existing interview role permissions: ' + source_button)
                for source in sources:
                    if counts[tuple(source[key] for key in KEYS)] != 1:
                        raise RuntimeError('Ambiguous source role permission')
                    for menu, buttons in targets.items():
                        for button in buttons:
                            row = {key: source[key] for key in KEYS}
                            row.update(menu_id=menu, button_id=button)
                            desired[tuple(row[key] for key in KEYS)] = row

            # Require the existing authenticated menu/button and tenant configuration.
            # Dataset bindings remain exclusively in resources/mappings.
            for menu, button in sorted({(row['menu_id'], row['button_id']) for row in desired.values()}):
                cur.execute("select mb.no_auth from zz_menu_button mb join zz_menu m on m.application_id=mb.application_id and m.menu_id=mb.menu_id and m.client='qw' join zz_tenant_menu_button t on t.application_id=mb.application_id and t.menu_id=mb.menu_id and t.button_id=mb.button_id and t.tenant_id='zz' and t.client='qw' where mb.application_id='hr' and mb.menu_id=%s and mb.button_id=%s", (menu, button))
                rows = cur.fetchall()
                if len(rows) != 1 or rows[0]['no_auth'] != 0:
                    raise RuntimeError('Missing authenticated LiveKit capability: ' + menu + '.' + button)

            base = int(time.time() * 1000) * 1000000
            for key, row in sorted(desired.items()):
                if counts[key] > 1:
                    raise RuntimeError('Duplicate existing LiveKit permission')
                if not counts[key]:
                    changes.append({'table': 'zz_permission', 'before': None,
                                    'after': {'id': base + len(changes) + 1, **row}})

            if args.apply and changes:
                stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                backup = ROOT / f'.local/livekit-permissions-{stamp}.json'
                with backup.open('x', encoding='utf-8') as stream:
                    backup.chmod(0o600)
                    json.dump({'existingPermissions': before, 'changes': changes}, stream,
                              ensure_ascii=False, default=str, indent=2)
                    stream.write('\n')
                for change in changes:
                    row = change['after']
                    cur.execute(sql.SQL('insert into zz_permission ({}) values ({})').format(
                        sql.SQL(',').join(map(sql.Identifier, row)),
                        sql.SQL(',').join(sql.Placeholder() for _ in row)), list(row.values()))
                cur.execute("select * from zz_permission where tenant_id='zz' and application_id='hr' order by id")
                after = {row['id']: dict(row) for row in cur.fetchall()}
                if any(after.get(row['id']) != row for row in before):
                    raise RuntimeError('Existing permissions changed; rolling back')
                for change in changes:
                    row = change['after']
                    if any(after[row['id']].get(key) != value for key, value in row.items()):
                        raise RuntimeError('Inserted permission verification failed')

    by_role = Counter(change['after']['role_id'] for change in changes)
    print(json.dumps({'mode': 'apply' if args.apply else 'check',
                      'permissionChanges': len(changes), 'byRole': dict(by_role),
                      'backup': str(backup) if backup else None,
                      'employeeRolesChanged': False, 'businessRowsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
