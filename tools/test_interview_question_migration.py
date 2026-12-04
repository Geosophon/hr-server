import unittest
from tools.migrations.interview_question_migration import BUTTONS, TABLES, metadata, proposed_grants


class InterviewQuestionMigrationTest(unittest.TestCase):
    def test_bank_has_only_query_and_detail(self):
        self.assertEqual({'search', 'detail'}, {button for menu, button, _, _ in BUTTONS if menu == 'interviewQuestionBank'})
        self.assertEqual(5, len(TABLES))

    def test_metadata_does_not_grant_roles_or_register_datasets(self):
        rows = metadata()
        self.assertEqual({'zz_menu', 'zz_menu_button', 'zz_tenant_menu_button'}, {table for table, _, _ in rows})
        menu = next(row for table, row, _ in rows if table == 'zz_menu')
        self.assertEqual('recruitment', menu['parent_menu_id'])
        self.assertEqual('面试题库', menu['menu_name'])
        self.assertTrue(all(row.get('no_auth') == 0 for table, row, _ in rows if table == 'zz_menu_button'))

    def test_query_bank_requires_both_existing_application_read_capabilities(self):
        rows = [{'role_id': role, 'menu_id': menu, 'button_id': button} for role, menu, button in [
            ('interviewer', 'interviewTaskList', 'detail'), ('recruiter', 'applicationList', 'search'),
            ('recruiter', 'applicationList', 'detail'), ('partial', 'applicationList', 'detail')]]
        self.assertEqual([('interviewer', 'interviewTaskList', 'questions'),
                          ('recruiter', 'interviewQuestionBank', 'search'),
                          ('recruiter', 'interviewQuestionBank', 'detail')], proposed_grants(rows))


if __name__ == '__main__':
    unittest.main()
