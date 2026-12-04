"""Offline checks for least-privilege inheritance; does not connect to a database."""
import unittest
from tools.migrations.interview_interest_migration import role_buttons, PLAN_BUTTONS


class InterviewInterestMigrationTest(unittest.TestCase):
    @staticmethod
    def rows(role, pairs):
        return [dict(role_id=role, menu_id=menu, button_id=button) for menu, button in pairs]

    def test_readers_get_only_the_people_reader(self):
        permissions = self.rows('reader', [('applicationList', 'search'), ('applicationList', 'detail')])
        self.assertEqual(role_buttons(permissions), [('reader', 'interests')])
        self.assertEqual(role_buttons(permissions[:1]), [])

    def test_shortcut_requires_existing_full_plan_permissions(self):
        permissions = self.rows('scheduler', [('applicationList', 'search'), ('applicationList', 'detail')]
                                + [('appointmentList', button) for button in PLAN_BUTTONS])
        self.assertEqual(set(role_buttons(permissions)), {('scheduler', 'interests'), ('scheduler', 'arrangeInterview')})
        for button in PLAN_BUTTONS:
            reduced = [row for row in permissions if (row['menu_id'], row['button_id']) != ('appointmentList', button)]
            self.assertNotIn(('scheduler', 'arrangeInterview'), role_buttons(reduced))

    def test_permissions_are_not_merged_between_roles(self):
        permissions = self.rows('reader', [('applicationList', 'search'), ('applicationList', 'detail')])
        permissions += self.rows('scheduler', [('appointmentList', button) for button in PLAN_BUTTONS])
        self.assertEqual(role_buttons(permissions), [('reader', 'interests')])


if __name__ == '__main__':
    unittest.main()
