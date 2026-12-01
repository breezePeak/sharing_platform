ALTER TABLE pull_listener_run ADD COLUMN discovered_file_count integer NOT NULL DEFAULT 0;
CREATE INDEX pull_listener_recent_discoveries ON pull_listener_run(ended_at DESC) WHERE discovered_file_count > 0;

ALTER TABLE pull_listener_candidate ADD COLUMN observed_files text NOT NULL DEFAULT '[]';
UPDATE pull_listener_candidate m SET observed_files=coalesce((
    SELECT json_agg(file ->> 'path')::text
    FROM json_array_elements(c.observation::json -> 'files') file
    WHERE NOT coalesce((file ->> 'notReady')::boolean, false)
), '[]')
FROM pull_candidate c WHERE m.candidate_key=c.candidate_key AND m.last_run_id IS NOT NULL;
