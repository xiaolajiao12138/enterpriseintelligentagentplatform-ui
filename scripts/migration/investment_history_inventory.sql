-- 在旧 gims 库执行，按已确认的投资助手范围返回一行汇总。
-- 附件按会话归档及生成件发布关系统计，消息与附件的精确关联由导出后的内容块核对。
WITH sessions AS (SELECT s.id, s.tenant_id, s.user_id, s.created_at, s.last_message_at
                  FROM agent_platform.agent_sessions s
                  WHERE s.tenant_id = 'default'
                    AND s.status_cd = 'VALID'
                    AND COALESCE(NULLIF(BTRIM(s.agent_type::text), ''), 'default-chat') = 'default-chat'),
     messages AS (SELECT m.session_id, m.user_id, m.role, m.run_id, m.generation_status
                  FROM agent_platform.agent_messages m
                           JOIN sessions s
                                ON s.id = m.session_id AND s.tenant_id = m.tenant_id AND s.user_id = m.user_id
                  WHERE m.status_cd = 'VALID'
                    AND m.role IN ('USER', 'ASSISTANT')),
     run_rows AS (SELECT r.run_id, r.user_id
                  FROM agent_platform.agent_runs r
                           JOIN sessions s
                                ON s.id = r.session_id AND s.tenant_id = r.tenant_id AND s.user_id = r.user_id
                  WHERE r.status_cd = 'VALID'),
     run_keys AS (SELECT run_id, user_id
                  FROM run_rows
                  UNION
                  SELECT run_id, user_id
                  FROM messages
                  WHERE run_id IS NOT NULL
                    AND run_id <> ''),
     published_outputs AS (SELECT DISTINCT b.dispatch_files_id AS file_id
                           FROM agent_platform.agent_files_business b
                                    JOIN run_keys r
                                         ON r.run_id = SUBSTRING(b.business_id FROM '^AGENT_OUTPUT:(.+):[a-f0-9]{32}$')
                                             AND r.user_id = b.create_user
                           WHERE b.files_sort = 'AGENT_OUTPUT'
                             AND b.files_nature = 'GENERATED'
                             AND b.status_cd IS DISTINCT
FROM 'DELETED'
    ), versions AS (
SELECT v.file_id, v.file_role
FROM agent_platform.user_file_item_versions v
    JOIN agent_platform.user_file_items i
ON i.item_id = v.item_id AND i.status_cd = 'VALID'
    JOIN agent_platform.user_file_spaces p ON p.space_id = i.space_id AND p.status_cd = 'VALID'
    JOIN sessions s ON s.id:: text = v.session_id:: text
    AND s.tenant_id = p.tenant_id AND s.user_id = p.owner_user_id
    LEFT JOIN agent_platform.agent_files f ON f.agent_files_id = v.file_id
WHERE v.status_cd = 'VALID'
  AND i.item_type = 'FILE'
  AND p.space_type = 'USER'
  AND (
    (v.file_role = 'INPUT'
  AND v.source_type = 'CHAT_UPLOAD'
  AND (f.agent_files_id IS NULL
   OR (f.data_source = 2
  AND f.create_user = s.user_id)))
   OR (v.file_role = 'OUTPUT'
  AND v.source_type IN ('CHAT_AGENT_GENERATED'
    , 'FORM_AGENT_GENERATED'
    , 'CAPITAL_REPORT_GENERATED'
    , 'PROJECT_FLOW_GENERATED'))
    )
    )
    , file_candidates AS (
SELECT file_role, file_id
FROM versions
UNION ALL
SELECT 'OUTPUT', file_id
FROM published_outputs
    ), files AS (
SELECT file_id, BOOL_OR(file_role = 'INPUT') AS is_input, BOOL_OR(file_role = 'OUTPUT') AS is_output
FROM file_candidates
WHERE file_id IS NOT NULL
GROUP BY file_id
    ), session_totals AS (
SELECT COUNT (DISTINCT user_id) AS user_count, COUNT (*) AS session_count, MIN(created_at) AS first_session_at, MAX(COALESCE (last_message_at, created_at)) AS last_activity_at
FROM sessions
    ), message_totals AS (
SELECT COUNT (*) AS message_count, COUNT (DISTINCT session_id) AS sessions_with_messages, COUNT (CASE WHEN role = 'USER' THEN 1 END) AS user_message_count, COUNT (CASE WHEN role = 'ASSISTANT' THEN 1 END) AS assistant_message_count, COUNT (CASE WHEN generation_status = 'STREAMING' THEN 1 END) AS streaming_message_count
FROM messages
    ), version_totals AS (
SELECT COUNT (CASE WHEN file_role = 'INPUT' THEN 1 END) AS input_archived_versions, COUNT (CASE WHEN file_role = 'OUTPUT' THEN 1 END) AS output_archived_versions
FROM versions
    ), file_totals AS (
SELECT COUNT (CASE WHEN d.is_input THEN 1 END) AS input_file_count, COUNT (CASE WHEN d.is_output THEN 1 END) AS output_file_count, COUNT (*) AS distinct_file_count, COUNT (CASE WHEN f.agent_files_id IS NULL OR NULLIF(BTRIM(f.files_path), '') IS NULL THEN 1 END)
    AS missing_or_invalid_file_metadata, COALESCE (SUM(CASE WHEN NULLIF(BTRIM(f.files_path), '') IS NOT NULL THEN f.files_size END), 0)
    AS bytes_with_valid_file_metadata
FROM files d
    LEFT JOIN agent_platform.agent_files f
ON f.agent_files_id = d.file_id AND f.status_cd = '0'
    )
SELECT 'default'                       AS tenant_id,
       'default-chat'                  AS agent_type,
       s.*,
       m.*,
       (SELECT COUNT(*)
        FROM agent_platform.agent_session_contexts c
                 JOIN sessions h ON h.id = c.session_id AND h.tenant_id = c.tenant_id
        WHERE c.status_cd = 'VALID')   AS session_context_count,
       (SELECT COUNT(*) FROM run_rows) AS run_count,
       v.*,
       f.*,
       (SELECT COUNT(*)
        FROM published_outputs p
        WHERE NOT EXISTS (SELECT 1 FROM versions w WHERE w.file_role = 'OUTPUT' AND w.file_id = p.file_id))
                                       AS published_output_without_archive
FROM session_totals s
         CROSS JOIN message_totals m
         CROSS JOIN version_totals v
         CROSS JOIN file_totals f;
