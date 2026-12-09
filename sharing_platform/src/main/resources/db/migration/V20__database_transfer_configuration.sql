CREATE TABLE transfer_caller (
    id varchar(100) PRIMARY KEY,
    endpoint_ids varchar(36)[] NOT NULL DEFAULT '{}' CHECK (array_position(endpoint_ids, NULL) IS NULL),
    notification_url varchar(1000),
    xml_feedback_url varchar(1000),
    xml_completion_url varchar(1000)
);

ALTER TABLE push_route ADD COLUMN notification_url varchar(1000);
ALTER TABLE push_route ADD COLUMN legacy_version text;
