ALTER TABLE exam_item ADD COLUMN service_duration_seconds integer
    CHECK (service_duration_seconds > 0);
COMMENT ON COLUMN exam_item.service_duration_seconds IS
    'Expected service duration in exact whole seconds; NULL means not configured, never a default duration.';
