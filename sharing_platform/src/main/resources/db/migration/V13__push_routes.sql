CREATE TABLE push_route (
    caller_id varchar(100) NOT NULL,
    route_type varchar(100) NOT NULL,
    endpoint_id varchar(36) NOT NULL REFERENCES endpoint(id),
    source_ref varchar(100) NOT NULL,
    target_root varchar(1000) NOT NULL,
    enabled boolean NOT NULL,
    edit_version integer NOT NULL DEFAULT 1 CHECK (edit_version > 0),
    PRIMARY KEY (caller_id, route_type)
);
