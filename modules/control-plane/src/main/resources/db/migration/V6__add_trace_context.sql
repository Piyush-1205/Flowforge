-- W3C traceparent of the request that submitted the execution. Outbox rows copy it into a Kafka header, so every
-- dispatch and lifecycle event of an execution joins the submitter's trace even though it is published later by a
-- scheduler thread. NULL when the execution was created without an active trace.
ALTER TABLE workflow_executions ADD COLUMN trace_parent varchar(55);
ALTER TABLE outbox_events ADD COLUMN trace_parent varchar(55);
