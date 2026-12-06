ALTER TABLE parcel_event
    ADD COLUMN trace_id VARCHAR(64) NULL,
    ADD KEY ix_parcel_event_trace_id (trace_id);

ALTER TABLE outbox_event
    ADD COLUMN trace_id VARCHAR(64) NULL,
    ADD KEY ix_outbox_event_trace_id (trace_id);
