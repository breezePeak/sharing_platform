CREATE TABLE pull_listener_discovery (
    run_id varchar(36) NOT NULL REFERENCES pull_listener_run(id),
    candidate_key varchar(64) NOT NULL REFERENCES pull_candidate(candidate_key),
    file_ordinal bigint NOT NULL,
    relative_path text NOT NULL,
    transfer_id varchar(36) REFERENCES pull_transfer(id),
    missing boolean NOT NULL DEFAULT false,
    PRIMARY KEY (run_id, candidate_key, file_ordinal)
);

CREATE INDEX pull_listener_discovery_pending ON pull_listener_discovery(candidate_key, run_id)
    WHERE transfer_id IS NULL AND NOT missing;
