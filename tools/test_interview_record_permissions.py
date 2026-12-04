import unittest

from tools.migrations.interview_record_permissions_migration import inherit_record_permissions, record_permission


class InterviewRecordPermissionsTest(unittest.TestCase):
    def setUp(self):
        self.permission = {
            'id': 123, 'tenant_id': 'zz', 'application_id': 'hr',
            'role_id': 'hr_recruiter', 'menu_id': 'applicationList', 'button_id': 'detail',
        }

    def test_only_business_supported_roles_inherit_the_same_menu_detail_access(self):
        for menu, role in [('applicationList', 'hr_recruiter'), ('applicationList', 'hr_approver'),
                           ('appointmentList', 'hr_recruiter')]:
            source = {**self.permission, 'menu_id': menu, 'role_id': role}
            inherited = record_permission(source)
            self.assertEqual(inherited['button_id'], 'recordDetail')
            self.assertEqual({**inherited, 'button_id': 'detail'}, {k: v for k, v in source.items() if k != 'id'})
            self.assertEqual(source['button_id'], 'detail')

    def test_unrelated_tenants_apps_roles_menus_and_operations_are_rejected(self):
        for field, value in [('tenant_id', 'other'), ('application_id', 'other'),
                             ('role_id', 'hr_interviewer'), ('role_id', 'hr_settings'),
                             ('menu_id', 'offerList'), ('button_id', 'search')]:
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                record_permission({**self.permission, field: value})
        with self.assertRaises(ValueError):
            record_permission({**self.permission, 'menu_id': 'appointmentList', 'role_id': 'hr_approver'})

    def test_migration_requires_authenticated_buttons_and_existing_source_permissions(self):
        source = self.permission

        class Cursor:
            def execute(self, query, params):
                self.query, self.params = query, params

            def fetchall(self):
                if 'zz_menu_button' in self.query:
                    return [{'no_auth': 0}]
                return [source] if self.params[0] == 'applicationList' else []

        rows = []
        inherit_record_permissions(Cursor(), lambda table, row, keys: rows.append((table, row, keys)))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0][0], 'zz_permission')
        self.assertEqual(rows[0][1], record_permission(source))

        class PublicCursor(Cursor):
            def fetchall(self):
                return [{'no_auth': 1}]

        with self.assertRaises(AssertionError):
            inherit_record_permissions(PublicCursor(), lambda *args: self.fail('Must retain authentication'))


if __name__ == '__main__':
    unittest.main()
