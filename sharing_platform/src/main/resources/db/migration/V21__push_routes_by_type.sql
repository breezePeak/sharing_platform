DO $$
DECLARE
    duplicate_types text;
BEGIN
    SELECT string_agg(route_type, ', ' ORDER BY route_type)
    INTO duplicate_types
    FROM (SELECT route_type FROM push_route GROUP BY route_type HAVING count(*) > 1) duplicates;
    IF duplicate_types IS NOT NULL THEN
        RAISE EXCEPTION '推送路由存在重复的任务单类型：%。升级前请核对旧路由，为每种类型保留一条记录。', duplicate_types;
    END IF;
END
$$;

ALTER TABLE push_route DROP CONSTRAINT push_route_pkey;
ALTER TABLE push_route RENAME COLUMN caller_id TO legacy_caller_id;
ALTER TABLE push_route ALTER COLUMN legacy_caller_id DROP NOT NULL;
ALTER TABLE push_route ADD PRIMARY KEY (route_type);
