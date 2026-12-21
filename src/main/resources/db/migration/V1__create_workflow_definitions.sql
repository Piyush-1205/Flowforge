CREATE TABLE workflow_definitions (
    id              UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    name            VARCHAR(100) NOT NULL,
    version         INTEGER      NOT NULL CHECK (version > 0),
    definition_json JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_workflow_definitions_name_version UNIQUE (name, version)
);
