-- Agent角色与头像标识跟随类型定义revision保存，不存储头像二进制内容。
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'agent_definition'
      AND column_name = 'agent_role'
  ) THEN
    ALTER TABLE agent_definition ADD COLUMN agent_role VARCHAR(8);
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'agent_definition'
      AND column_name = 'avatar_file_id'
  ) THEN
    ALTER TABLE agent_definition ADD COLUMN avatar_file_id VARCHAR(240);
  END IF;
END;
$$;

COMMENT ON COLUMN agent_definition.agent_role IS 'Agent角色：MAIN主Agent、SUB子Agent；NULL表示历史记录未设置';
COMMENT ON COLUMN agent_definition.avatar_file_id IS 'Agent头像文件标识，不保存文件内容';
