import copy
import json
from pathlib import Path
import unittest
import subprocess
import sys
import tempfile

from contracts.k4.validate import EnvelopeValidationError, validate_envelope

ROOT = Path(__file__).resolve().parents[3]
EXAMPLE = ROOT / 'docs/接口契约/合成示例/K4-预约取消事件草案.json'


class EnvelopeContractTest(unittest.TestCase):
    def setUp(self):
        self.event = json.loads(EXAMPLE.read_text(encoding='utf-8-sig'))

    def assert_invalid(self, event, profile='base'):
        with self.assertRaises(EnvelopeValidationError):
            validate_envelope(event, profile=profile)

    def test_synthetic_example_in_both_profiles_and_no_mutation(self):
        before = copy.deepcopy(self.event)
        validate_envelope(self.event)
        validate_envelope(self.event, profile='proposed-draft')
        self.assertEqual(before, self.event)

    def test_each_base_required_field(self):
        for field in ('schemaVersion', 'eventId', 'tenantId', 'aggregateType',
                      'aggregateId', 'aggregateVersion', 'eventType', 'occurredAt',
                      'correlationId', 'causationId', 'payload'):
            with self.subTest(field=field):
                event = copy.deepcopy(self.event)
                del event[field]
                self.assert_invalid(event)

    def test_invalid_versions(self):
        for field in ('schemaVersion', 'aggregateVersion', 'payloadVersion'):
            for value in (True, False, 0, -1, 1.5, '1', None):
                with self.subTest(field=field, value=value):
                    event = copy.deepcopy(self.event)
                    event[field] = value
                    self.assert_invalid(event)

    def test_unsupported_envelope_version(self):
        self.event['schemaVersion'] = 2
        self.assert_invalid(self.event)

    def test_identifiers_cannot_be_empty_whitespace_or_wrong_type(self):
        for field in ('eventId', 'tenantId', 'aggregateType', 'aggregateId',
                      'eventType', 'correlationId', 'causationId'):
            for value in ('', ' \t\n', 7, None, [], {}):
                with self.subTest(field=field, value=value):
                    event = copy.deepcopy(self.event)
                    event[field] = value
                    self.assert_invalid(event)

    def test_payload_must_be_object(self):
        for value in (None, [], 'text', 1, True):
            with self.subTest(value=value):
                self.event['payload'] = value
                self.assert_invalid(self.event)

    def test_root_must_be_object(self):
        for value in (None, [], 3, 'event', True):
            with self.subTest(value=value):
                self.assert_invalid(value)

    def test_invalid_time_format_or_calendar(self):
        for value in ('2026-12-08', '2026-12-08T02:00:00',
                      '2026-12-08T10:00:00+08:00', '2026-02-30T02:00:00Z',
                      '2026-12-08T24:00:00Z', '2026-12-08T02:00:60Z',
                      '2026-12-08t02:00:00z', '2026-12-08T02:00:00Z\n'):
            with self.subTest(value=value):
                self.event['occurredAt'] = value
                self.assert_invalid(self.event)

    def test_valid_utc_fraction_and_leap_day(self):
        for value in ('2028-02-29T23:59:59Z', '2026-12-08T02:00:00.123456789Z'):
            with self.subTest(value=value):
                self.event['occurredAt'] = value
                validate_envelope(self.event)

    def test_proposed_fields_optional_in_base_required_in_draft(self):
        for field in ('payloadVersion', 'causationType'):
            with self.subTest(field=field):
                event = copy.deepcopy(self.event)
                del event[field]
                validate_envelope(event)
                self.assert_invalid(event, 'proposed-draft')
        del self.event['payload']['operationRef']
        validate_envelope(self.event)
        self.assert_invalid(self.event, 'proposed-draft')

    def test_proposed_fields_validated_when_present(self):
        self.event['causationType'] = 'MODEL'
        self.assert_invalid(self.event)
        self.event['causationType'] = 'EVENT'
        self.event['payload']['operationRef'] = ' '
        self.assert_invalid(self.event)

    def test_causation_event_preserves_current_operation_reference(self):
        self.event['causationType'] = 'EVENT'
        self.event['causationId'] = 'evt-upstream-synthetic'
        validate_envelope(self.event, profile='proposed-draft')

    def test_base_does_not_claim_payload_registry_or_extension_policy(self):
        self.event['eventType'] = 'UnregisteredSyntheticEvent'
        self.event['futureField'] = {'draft': True}
        self.event['payload'] = {}
        validate_envelope(self.event)

    def test_traceparent_only_has_structural_check(self):
        self.event['traceparent'] = 123
        self.assert_invalid(self.event)

    def test_errors_do_not_echo_event_values(self):
        self.event['aggregateVersion'] = 'synthetic-secret-marker'
        try:
            validate_envelope(self.event)
        except EnvelopeValidationError as error:
            self.assertNotIn('synthetic-secret-marker', str(error))
            self.assertIn('aggregateVersion', str(error))
        else:
            self.fail('invalid version accepted')

    def test_cli_valid_example(self):
        result = subprocess.run(
            [sys.executable, '-B', '-m', 'contracts.k4.validate', str(EXAMPLE),
             '--profile', 'proposed-draft'], cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('VALID DRAFT STRUCTURE', result.stdout)

    def test_cli_invalid_json_and_structure_return_nonzero_without_content(self):
        for content in ('{"eventId":', '{"eventId":"synthetic-secret-marker"}'):
            with self.subTest(content=content), tempfile.TemporaryDirectory() as directory:
                event_path = Path(directory) / 'event.json'
                event_path.write_text(content, encoding='utf-8')
                result = subprocess.run(
                    [sys.executable, '-B', '-m', 'contracts.k4.validate', str(event_path)],
                    cwd=ROOT, capture_output=True, text=True)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertNotIn('synthetic-secret-marker', result.stdout + result.stderr)
                self.assertIn('INVALID', result.stdout)

    def test_unknown_profile_is_not_silently_accepted(self):
        with self.assertRaises(ValueError):
            validate_envelope(self.event, profile='production')


if __name__ == '__main__':
    unittest.main()
