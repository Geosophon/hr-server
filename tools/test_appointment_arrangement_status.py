"""Run the dataset's portable EXISTS expression against isolated synthetic rows."""
import json
from pathlib import Path
import sqlite3
import unittest


class AppointmentArrangementStatusTest(unittest.TestCase):
    def setUp(self):
        settings = Path(__file__).resolve().parents[1] / 'src/main/resources/dataset-settings/hr/recruitment.appointments.json'
        cols = json.loads(settings.read_text())['joins']['cols']
        self.expression = next(col for col in cols if col.endswith(' as arrangement_submitted'))
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.execute('create table hr_notification_task (tenant_id text, application_id text, appointment_id integer, appointment_revision integer, event_type text, state text)')

    def submitted(self, kind='appointment', state='confirmed'):
        return bool(self.db.execute(f"select {self.expression} from (select 'zz' tenant_id, 'hr' application_id, 10 id, 3 revision, ? record_kind, ? state) t1", [kind, state]).fetchone()[0])

    def notice(self, tenant='zz', app='hr', appointment=10, revision=3, event='meeting_ready', state='pending'):
        self.db.execute('insert into hr_notification_task values (?,?,?,?,?,?)', [tenant, app, appointment, revision, event, state])

    def test_no_notice_is_unprepared(self):
        self.assertFalse(self.submitted())

    def test_current_legacy_and_new_sends_are_arranged(self):
        for event in ['meeting_ready', 'meeting_arrangement_sent']:
            for state in ['pending', 'running', 'blocked', 'failed', 'succeeded']:
                with self.subTest(event=event, state=state):
                    self.db.execute('delete from hr_notification_task')
                    self.notice(event=event, state=state)
                    self.assertTrue(self.submitted())
                    self.assertFalse(self.submitted('proposal'))

    def test_finishing_preserves_the_send_of_the_last_active_revision(self):
        self.notice(revision=2)
        self.assertFalse(self.submitted())
        for state in ['completed', 'no_show', 'cancelled', 'replaced']:
            self.assertTrue(self.submitted(state=state))
        self.db.execute('delete from hr_notification_task')
        self.notice(revision=1)
        self.assertFalse(self.submitted(state='completed'))

    def test_old_revision_other_scope_and_confirmation_notices_do_not_count(self):
        for notice in [dict(revision=2), dict(tenant='other'), dict(app='other'), dict(appointment=11), dict(event='confirmed'), dict(event='reminder_15')]:
            self.notice(**notice)
        self.assertFalse(self.submitted())


if __name__ == '__main__':
    unittest.main()
