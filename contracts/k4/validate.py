"""K4 draft structural validation. No IO other than reading the local schema."""
import argparse
import copy
from datetime import datetime
import json
from pathlib import Path
import re

from jsonschema import Draft202012Validator, FormatChecker

SCHEMA_PATH = Path(__file__).resolve().parents[2] / 'docs/接口契约/结构定义/K4-事件信封草案.schema.json'
UTC_PATTERN = re.compile(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?Z')
CHECKER = FormatChecker()


@CHECKER.checks('medslot-utc-instant-draft', raises=ValueError)
def is_utc_instant(value):
    if not isinstance(value, str) or not UTC_PATTERN.fullmatch(value):
        return False
    # Check the real calendar without rounding or rewriting the original fraction.
    datetime.strptime(value[:19], '%Y-%m-%dT%H:%M:%S')
    return True


class EnvelopeValidationError(ValueError):
    """Invalid draft structure; message intentionally excludes input values."""


def load_validator(profile='base'):
    if profile not in ('base', 'proposed-draft'):
        raise ValueError('Unknown draft validation profile')
    schema = json.loads(SCHEMA_PATH.read_text(encoding='utf-8-sig'))
    if profile == 'proposed-draft':
        schema = copy.deepcopy(schema)
        schema['allOf'] = [{'$ref': '#/$defs/proposedFields'}]
    Draft202012Validator.check_schema(schema)
    return Draft202012Validator(schema, format_checker=CHECKER)


def validate_envelope(event, *, profile='base'):
    """Raise on invalid structure; return None without changing the event.

    Base does not require proposed fields. Neither profile checks authority,
    registered payload semantics, transactionality, deduplication or delivery.
    """
    for error in load_validator(profile).iter_errors(event):
        # Schema paths are controlled by the local schema, unlike payload values/keys.
        schema_path = '/'.join(str(part) for part in error.absolute_schema_path)
        raise EnvelopeValidationError('K4 draft structure invalid at schema/' + schema_path)


def main():
    parser = argparse.ArgumentParser(description='Validate local K4 DRAFT structure only')
    parser.add_argument('event_file', type=Path)
    parser.add_argument('--profile', choices=('base', 'proposed-draft'), default='base')
    args = parser.parse_args()
    try:
        event = json.loads(args.event_file.read_text(encoding='utf-8-sig'))
        validate_envelope(event, profile=args.profile)
    except (OSError, ValueError):
        # Do not print parsed content, file paths, or raw decoder/validation errors.
        print('INVALID: unreadable JSON or invalid K4 draft structure')
        return 1
    print('VALID DRAFT STRUCTURE: ' + args.profile + ' (no authority or delivery guarantee)')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
