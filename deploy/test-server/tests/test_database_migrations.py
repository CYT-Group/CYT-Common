from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch


MODULE = runpy.run_path(str(Path(__file__).parents[1] / 'migrate-database.py'))


class MigrationPolicyTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)

    def write(self, name, content=b'SELECT 1;\n'):
        path = self.directory / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        return path

    def inspect_result(self, *, running=True, database='cyt_common'):
        return SimpleNamespace(stdout=json.dumps([{
            'State': {'Running': running},
            'Config': {'Env': ['POSTGRES_DB=' + database, 'POSTGRES_USER=common',
                               'POSTGRES_PASSWORD=fixture=password']},
        }]))

    def test_legacy_and_new_versions_sort_in_execution_order(self):
        for name in reversed(tuple(MODULE['LEGACY_MIGRATIONS'])):
            self.write(name)
        self.write('V20261112_002__add_index.sql')
        self.write('V20261112_001__add_column.sql')
        files = MODULE['check_migrations'](self.directory)
        self.assertEqual(
            [*MODULE['LEGACY_MIGRATIONS'], 'V20261112_001__add_column.sql', 'V20261112_002__add_index.sql'],
            [file.name for file in files],
        )

    def test_current_repository_versions_pass_without_rewriting_them(self):
        root = Path(__file__).resolve().parents[3]
        files = MODULE['check_migrations'](root / MODULE['MIGRATION_PATH'])
        self.assertTrue(set(MODULE['LEGACY_MIGRATIONS']).issubset({f.name for f in files}))

    def sample_history(self):
        # Saved shape of Flyway 11 info against the ordinary main directory.
        rows = [
            ('20261208.001', 'grant portal and oa meeting rooms', 'Missing'),
            ('20261214.001', 'portal wecom document creation', 'Missing'),
            ('20261215.901', 'wecom member search snapshot', 'Missing'),
            ('20261215.902', 'raise drive nas list quota', 'Missing'),
            ('20261209.001', 'wecom member search snapshot', 'Ignored'),
            ('20261211.001', 'raise drive nas list quota', 'Ignored'),
        ]
        return {'migrations': [dict(version=v, description=d, state=s, type='SQL') for v, d, s in rows]}

    def test_standard_and_empty_databases_keep_canonical_sql(self):
        for state in ['Pending', 'Success']:
            rows = self.sample_history()['migrations'][-2:]
            for row in rows:
                row['state'] = state
            self.assertFalse(MODULE['uses_test_history']({'migrations': rows}))
        self.assertFalse(MODULE['uses_test_history']({'migrations': []}))

    def test_partial_ambiguous_or_failed_history_is_rejected(self):
        for field, value in [('state', 'Failed'), ('type', 'BASELINE'), ('description', 'different')]:
            report = self.sample_history()
            report['migrations'][0][field] = value
            with self.assertRaises(ValueError):
                MODULE['uses_test_history'](report)
        rows = self.sample_history()['migrations']
        for invalid in [rows[1:], rows[:-1], rows + rows, None]:
            with self.assertRaises(ValueError):
                MODULE['uses_test_history']({'migrations': invalid})
        rows[-1]['state'] = 'Success'
        with self.assertRaises(ValueError):
            MODULE['uses_test_history']({'migrations': rows})

    def test_real_test_history_rebuilds_exact_versions_and_keeps_future_changes(self):
        root = Path(__file__).resolve().parents[3]
        files = MODULE['check_migrations'](root / MODULE['MIGRATION_PATH'])
        future = self.write('V20991231_001__example.sql')
        files.append(future)
        self.assertTrue(MODULE['uses_test_history'](self.sample_history()))
        with MODULE['test_history_directory'](files) as staged:
            self.assertEqual(len(files) + 2, len(list(staged.glob('*.sql'))))
            for source, installed, keep, _ in MODULE['TEST_HISTORY']:
                expected = (root / MODULE['MIGRATION_PATH'] / source).read_bytes()
                self.assertEqual(expected, (staged / installed).read_bytes())
                self.assertEqual(keep, (staged / source).exists())
            self.assertEqual(future.read_bytes(), (staged / future.name).read_bytes())
        self.assertFalse(staged.exists())

    def test_changed_mapping_source_and_reserved_version_collision_fail_closed(self):
        root = Path(__file__).resolve().parents[3]
        files = MODULE['check_migrations'](root / MODULE['MIGRATION_PATH'])
        changed = self.write(MODULE['TEST_HISTORY'][0][0])
        conflict = self.write('V20261215_901__another_operation.sql')
        for invalid in [files + [conflict], [changed if p.name == changed.name else p for p in files]]:
            with self.assertRaises(ValueError), MODULE['test_history_directory'](invalid):
                self.fail('invalid history accepted')

    def test_default_entry_uses_same_database_network_and_strict_validation(self):
        root = Path(__file__).resolve().parents[3]
        config = {'services': {'app': {'environment': {
            'ENV': 'test', 'POSTGRES_URL': 'jdbc:postgresql://cloud.invalid:5432/test',
            'POSTGRES_USERNAME': 'gateway', 'POSTGRES_PASSWORD': 'fixture-password'}}}}
        for action in ['info', 'validate', 'migrate']:
            with self.subTest(action=action), patch('sys.stdin', io.StringIO(json.dumps(config))), \
                    patch('subprocess.run') as run:
                run.return_value.stdout = json.dumps(self.sample_history())
                MODULE['main'](['--root', str(root), '--external-compose-stdin',
                                '--network-container', 'active-app', action])
                probe, release = run.call_args_list
                self.assertEqual(['-outputType=json', 'info'], probe.args[0][-2:])
                self.assertTrue(probe.kwargs['capture_output'])
                self.assertEqual(probe.kwargs['env'], release.kwargs['env'])
                self.assertEqual(action, release.args[0][-1])
                for call in (probe, release):
                    self.assertIn('container:active-app', call.args[0])
                    self.assertIn('-outOfOrder=false', call.args[0])
                    self.assertIn('-ignoreMigrationPatterns=', call.args[0])
                    self.assertNotIn('fixture-password', str(call.args))

    def test_duplicate_version_is_rejected(self):
        self.write('V20261112_001__first.sql')
        self.write('V20261112_001__second.sql')
        with self.assertRaisesRegex(ValueError, '重复'):
            MODULE['check_migrations'](self.directory)

    def test_invalid_names_dates_and_repeatables_are_rejected(self):
        for name in ['update.sql', 'R__seed.sql', 'V20261301_001__bad.sql',
                     'V20261112_000__bad.sql', 'V7__new_change.sql',
                     'V1__renamed_initial_schema.sql', 'V20261112_1__bad.sql']:
            with self.subTest(name=name):
                path = self.write(name)
                with self.assertRaises(ValueError):
                    MODULE['check_migrations'](self.directory)
                path.unlink()

    def test_nested_sql_is_rejected(self):
        self.write('nested/V20261112_001__change.sql')
        with self.assertRaisesRegex(ValueError, '直接放'):
            MODULE['check_migrations'](self.directory)

    def test_sql_encoding_content_and_line_endings_are_checked(self):
        for content in [b'\xef\xbb\xbfSELECT 1;\n', b'\xffSELECT 1;', b' \n', b'SELECT 1;\r\n']:
            with self.subTest(content=content):
                self.write('V20261112_001__change.sql', content)
                with self.assertRaises(ValueError):
                    MODULE['check_migrations'](self.directory)

    def test_missing_or_empty_directory_is_not_silently_skipped(self):
        for directory in [self.directory, self.directory / 'missing']:
            with self.assertRaises(ValueError):
                MODULE['check_migrations'](directory)

    def test_flyway_is_strict_and_password_is_not_in_command_line(self):
        cmd = MODULE['flyway_command']('common-db', self.directory, MODULE['FLYWAY_IMAGE'], 'migrate')
        self.assertIn('container:common-db', cmd)
        self.assertIn(str(self.directory.resolve()) + ':/flyway/sql:ro', cmd)
        self.assertIn('FLYWAY_PASSWORD', cmd)
        self.assertFalse(any(item.startswith('FLYWAY_PASSWORD=') for item in cmd))
        for option in ['-baselineOnMigrate=false', '-cleanDisabled=true',
                       '-validateOnMigrate=true', '-validateMigrationNaming=true',
                       '-failOnMissingLocations=true', '-outOfOrder=false',
                       '-ignoreMigrationPatterns=', '-placeholderReplacement=false']:
            self.assertIn(option, cmd)
        self.assertEqual('flyway/flyway:11.20.2-alpine', MODULE['FLYWAY_IMAGE'])

    def test_destructive_and_repair_commands_are_not_exposed(self):
        for command in ['clean', 'repair', 'baseline', 'undo', 'lint']:
            with self.subTest(command=command), self.assertRaises(ValueError):
                MODULE['flyway_command']('common-db', self.directory, 'flyway:test', command)

    def test_database_configuration_is_read_without_printing_password(self):
        with patch('subprocess.run', return_value=self.inspect_result()) as run:
            environment = MODULE['database_environment']('test-db')
        self.assertEqual('jdbc:postgresql://127.0.0.1:5432/cyt_common', environment['FLYWAY_URL'])
        self.assertEqual('common', environment['FLYWAY_USER'])
        self.assertEqual('fixture=password', environment['FLYWAY_PASSWORD'])
        self.assertEqual(['docker', 'inspect', 'test-db'], run.call_args.args[0])

    def test_external_migration_uses_the_resolved_test_app_connection(self):
        config = {'services': {'app': {'environment': {
            'ENV': 'test', 'POSTGRES_URL': 'jdbc:postgresql://cloud.internal:5432/cyt_common',
            'POSTGRES_USERNAME': 'common_test', 'POSTGRES_PASSWORD': 'fixture=external',
        }}}}
        self.write('V20261112_001__change.sql')
        for network, options in [('host', []), ('container:common-app', ['--network-container', 'common-app'])]:
            with self.subTest(network=network), patch('sys.stdin', io.StringIO(json.dumps(config))), \
                    patch('subprocess.run') as run:
                MODULE['main'](['--root', str(self.directory), '--migrations-dir', str(self.directory),
                                '--external-compose-stdin', *options, 'info'])
                run.assert_called_once()
                command = run.call_args.args[0]
                self.assertEqual(network, command[command.index('--network') + 1])
                self.assertEqual('info', command[-1])
                self.assertEqual(config['services']['app']['environment']['POSTGRES_URL'],
                                 run.call_args.kwargs['env']['FLYWAY_URL'])
                self.assertNotIn('fixture=external', command)

    def test_stopped_database_and_unsafe_database_name_are_rejected(self):
        for result in [self.inspect_result(running=False), self.inspect_result(database='other?schema=public')]:
            with self.subTest(result=result.stdout), patch('subprocess.run', return_value=result):
                with self.assertRaises(ValueError):
                    MODULE['database_environment']('test-db')

    def test_missing_container_fields_are_rejected_without_leaking_environment(self):
        result = SimpleNamespace(stdout=json.dumps([{
            'State': {'Running': True}, 'Config': {'Env': ['UNRELATED_SECRET=fixture-private']},
        }]))
        with patch('subprocess.run', return_value=result), self.assertRaisesRegex(ValueError, 'POSTGRES_DB'):
            MODULE['database_environment']('unsupported-db')

    def test_invalid_container_response_is_rejected(self):
        for body in ['[]', '{}', '{invalid', '[{"State": {}}]']:
            with self.subTest(body=body), patch('subprocess.run', return_value=SimpleNamespace(stdout=body)):
                with self.assertRaises(ValueError):
                    MODULE['database_environment']('test-db')

    def test_lint_never_starts_a_subprocess(self):
        self.write('V20261112_001__change.sql')
        with patch('subprocess.run') as run, redirect_stdout(io.StringIO()):
            MODULE['main'](['--root', str(self.directory), '--migrations-dir', str(self.directory), 'lint'])
        run.assert_not_called()

    def test_ci_flyway_environment_cannot_redirect_or_truncate_release(self):
        self.write('V20261112_001__change.sql')
        with patch.dict(os.environ, {'FLYWAY_TARGET': '1', 'FLYWAY_SCHEMAS': 'other',
                                     'FLYWAY_PASSWORD': 'unrelated', 'COMMON_DATABASE_CONTAINER': 'fixture-db'}), \
                patch('subprocess.run', side_effect=[self.inspect_result(), SimpleNamespace(returncode=0)]) as run, \
                redirect_stdout(io.StringIO()):
            MODULE['main'](['--root', str(self.directory), '--migrations-dir', str(self.directory), 'migrate'])
        self.assertEqual('fixture-db', run.call_args_list[0].args[0][-1])
        child_environment = run.call_args.kwargs['env']
        self.assertEqual('fixture=password', child_environment['FLYWAY_PASSWORD'])
        self.assertNotIn('FLYWAY_TARGET', child_environment)
        self.assertNotIn('FLYWAY_SCHEMAS', child_environment)

    def test_sql_failure_is_returned_to_deployment_caller(self):
        self.write('V20261112_001__change.sql')
        failure = subprocess.CalledProcessError(7, ['docker', 'run'])
        with patch('subprocess.run', side_effect=[self.inspect_result(), failure]), redirect_stdout(io.StringIO()):
            with self.assertRaises(subprocess.CalledProcessError):
                MODULE['main'](['--root', str(self.directory), '--migrations-dir', str(self.directory), 'migrate'])


if __name__ == '__main__':
    unittest.main()
