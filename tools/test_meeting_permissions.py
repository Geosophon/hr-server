import unittest

from tools.migrations.meeting_dispatch_migration import recruiter_meeting_permissions, with_wecom_api


class MeetingPermissionsTest(unittest.TestCase):
    def setUp(self):
        self.permission = {
            'id': 123, 'tenant_id': 'zz', 'application_id': 'hr',
            'role_id': 'hr_recruiter', 'menu_id': 'appointmentList', 'button_id': 'meeting',
        }

    def test_only_four_meeting_actions_are_added_to_existing_recruiter_role(self):
        rows = recruiter_meeting_permissions(self.permission)
        self.assertEqual(
            [row['button_id'] for row in rows],
            ['autoMeeting', 'meetingPreview', 'confirmMeetingSend', 'meetingReconcile'],
        )
        for row in rows:
            self.assertNotIn('id', row)
            self.assertEqual({**row, 'button_id': 'meeting'}, {key: value for key, value in self.permission.items() if key != 'id'})
        self.assertEqual(self.permission['button_id'], 'meeting')

    def test_other_tenants_applications_roles_and_buttons_cannot_be_extended(self):
        for field, value in [('tenant_id', 'other'), ('application_id', 'other'), ('role_id', 'hr_interviewer'), ('menu_id', 'applicationList'), ('button_id', 'detail')]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                recruiter_meeting_permissions({**self.permission, field: value})

    def test_enabling_api_preserves_existing_capabilities_and_is_idempotent(self):
        before = 'LOGIN,DIRECTORY,EVENT'
        self.assertEqual(with_wecom_api(before), before + ',API')
        for current in [before + ',API', 'LOGIN, API,EVENT']:
            self.assertEqual(with_wecom_api(current), current)

    def test_missing_capabilities_do_not_silently_replace_connection_configuration(self):
        for current in [None, '', '  ']:
            with self.subTest(current=current), self.assertRaises(ValueError):
                with_wecom_api(current)


if __name__ == '__main__':
    unittest.main()
