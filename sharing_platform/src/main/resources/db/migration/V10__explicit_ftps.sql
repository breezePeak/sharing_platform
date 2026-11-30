ALTER TABLE endpoint_revision DROP CONSTRAINT endpoint_revision_protocol_check;
ALTER TABLE endpoint_revision ADD CONSTRAINT endpoint_revision_protocol_check CHECK (protocol IN ('FTP', 'SFTP', 'FTPS'));
