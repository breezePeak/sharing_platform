CREATE TABLE pull_source (
    id varchar(100) PRIMARY KEY,
    endpoint_id varchar(36) NOT NULL REFERENCES endpoint(id),
    config text NOT NULL,
    edit_version integer NOT NULL DEFAULT 1 CHECK (edit_version > 0)
);
