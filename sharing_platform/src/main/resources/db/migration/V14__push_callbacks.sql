CREATE TABLE push_callback (
    caller_id varchar(100) PRIMARY KEY,
    notify_path varchar(1000),
    feedback_path varchar(1000),
    completion_path varchar(1000),
    edit_version integer NOT NULL DEFAULT 1 CHECK (edit_version > 0)
);
