"""Add ordered agent model pools and durable round-robin selection. No binding or personnel changes."""
import argparse
import json
from tools.migrations.init_platform import ROOT, CONFIG, connect


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    with connect(CONFIG['hr.bootstrap']['business']) as db:
        db.set_session(readonly=not args.apply)
        with db.cursor() as cur:
            cur.execute('select current_user,current_schema()')
            assert cur.fetchone() == ('hr', 'hr'), 'Unexpected database scope'
            cur.execute('select count(*),count(*) filter(where model_id is not null) from hr_agent')
            before = cur.fetchone()
            cur.execute('select count(*) from hr_agent_version')
            versions = cur.fetchone()[0]
            if args.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext('hr-agent-model-pool-schema'))")
                cur.execute((ROOT / 'src/main/resources/db/agent_model_pool_schema.sql').read_text())
            cur.execute("select table_name,column_name from information_schema.columns where table_schema='hr' and ((table_name='hr_agent' and column_name in ('model_ids','model_cursor')) or (table_name='hr_agent_version' and column_name='model_snapshots')) order by table_name,column_name")
            columns = cur.fetchall()
            cur.execute("select count(*) from information_schema.tables where table_schema='hr' and table_name='hr_agent_model_selection'")
            selection_table = cur.fetchone()[0] == 1
            cur.execute('select count(*),count(*) filter(where model_id is not null) from hr_agent')
            assert cur.fetchone() == before, 'Existing agents/bindings changed'
            cur.execute('select count(*) from hr_agent_version')
            assert cur.fetchone()[0] == versions, 'Published versions changed'
            if args.apply:
                assert len(columns) == 3 and selection_table
    print(json.dumps({'mode': 'apply' if args.apply else 'check', 'columns': columns,
                      'selectionTablePresent': selection_table, 'existingAgents': before[0],
                      'legacyBindings': before[1], 'publishedVersions': versions,
                      'existingBindingsChanged': False, 'personnelGrantsChanged': False}, ensure_ascii=False))


if __name__ == '__main__':
    main()
