ALTER TABLE pull_listener ADD COLUMN archived boolean NOT NULL DEFAULT false;
ALTER TABLE pull_source ADD COLUMN archived boolean NOT NULL DEFAULT false;
ALTER TABLE push_route ADD COLUMN archived boolean NOT NULL DEFAULT false;

CREATE TABLE center_callback (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    caller_id varchar(100) NOT NULL
);
