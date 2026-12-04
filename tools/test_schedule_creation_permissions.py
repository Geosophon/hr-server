import unittest
from tools.migrations.schedule_creation_permissions_migration import dependent_permission, inherit_creation_permissions


class CreationPermissionsTest(unittest.TestCase):
    def source(self, **changes):
        return dict(id=9, tenant_id='zz', application_id='hr', menu_id='appointmentList', button_id='plan', role_id='custom_recruiter', **changes)

    def test_inherits_only_actions_from_existing_creator_and_preserves_role(self):
        for button in ('applications', 'digitalOffer'):
            result = dependent_permission(self.source(), button)
            self.assertEqual(result['role_id'], 'custom_recruiter')
            self.assertEqual(result['button_id'], button)
            self.assertNotIn('id', result)

    def test_rejects_wrong_scope_source_or_action(self):
        for field, value in [('tenant_id', 'other'), ('application_id', 'default'), ('menu_id', 'applicationList'), ('button_id', 'search'), ('role_id', '')]:
            source = self.source(); source[field] = value
            with self.assertRaises(ValueError):
                dependent_permission(source, 'applications')
        with self.assertRaises(ValueError):
            dependent_permission(self.source(), 'autoMeeting')

    def test_only_roles_with_plan_are_enumerated(self):
        source = self.source()
        class Cursor:
            def execute(self, query, params=()):
                self.query, self.params = query, params
            def fetchall(self):
                if 'select no_auth' in self.query:
                    return [{'no_auth': 0}]
                if 'select dataset_id' in self.query:
                    return [{'dataset_id': self.params[0]}]
                assert "button_id='plan'" in self.query
                return [source]
        changes = []
        inherit_creation_permissions(Cursor(), lambda table, row, keys: changes.append(row))
        self.assertEqual([row['button_id'] for row in changes], ['applications', 'digitalOffer'])
        self.assertTrue(all(row['role_id'] == 'custom_recruiter' for row in changes))


if __name__ == '__main__':
    unittest.main()
