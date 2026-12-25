-- Agent角色仅允许主Agent、子Agent或历史空值；头像引用文件元数据主键。
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'agent_definition_agent_role_ck'
      AND conrelid = 'agent_definition'::regclass
  ) THEN
    ALTER TABLE agent_definition
      ADD CONSTRAINT agent_definition_agent_role_ck
      CHECK (agent_role IS NULL OR agent_role IN ('MAIN', 'SUB'));
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'agent_definition_avatar_file_fk'
      AND conrelid = 'agent_definition'::regclass
  ) THEN
    ALTER TABLE agent_definition
      ADD CONSTRAINT agent_definition_avatar_file_fk
      FOREIGN KEY (avatar_file_id) REFERENCES file_object(id);
  END IF;
END;
$$;
