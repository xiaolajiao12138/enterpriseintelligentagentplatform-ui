-- 领域表保留权限和版本；本表只保存不可变正文。
CREATE TABLE platform_binary_content (
  category VARCHAR(16) NOT NULL CHECK (category IN ('file','skill','script','archive')),
  content_key TEXT NOT NULL CHECK (octet_length(content_key) BETWEEN 1 AND 2048),
  content BYTEA NOT NULL,
  size_bytes BIGINT NOT NULL CHECK (size_bytes >= 0),
  sha256 VARCHAR(64) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (category,content_key),
  CHECK (octet_length(content) = size_bytes)
);

CREATE TABLE platform_credential (
  name VARCHAR(120) PRIMARY KEY,
  encrypted_value TEXT NOT NULL,
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
