"""平台部署配置统一加载器（对齐 Spring Boot application-common / profile / credentials 配置合并契约）。

加载优先级（由低到高）：
1. 默认配置层（未显式指定外部配置文件时）：
   - config/application-common.yml（公共段 + 当前激活 profile 段）
   - config/application-{profile}.yml
   - config/credentials.local.yml
2. 显式外部配置文件层（当设置 NEWPLATFORM_CONFIG_FILE 或 SPRING_CONFIG_LOCATION 时，
   仅加载显式指定的配置文件列表，避免混入开发机本地默认内网地址）。
3. 进程环境变量（NEWPLATFORM_* / POSTGRES_* / EXTERNAL_API_*），拥有最高覆盖优先级。
"""

from __future__ import annotations

from dataclasses import dataclass, field
import os
from pathlib import Path
from typing import Any, Mapping
from urllib.parse import parse_qs, unquote, urlsplit

from sqlalchemy import URL, create_engine
import yaml

from service.docling_parser import DoclingSettings
from service.file_storage import FileStorageSettings
from service.personal_files_and_memory import MemoryVectorSettings
from service.vector_credentials import KnowledgeVectorSettings


PROJECT_ROOT = Path(__file__).resolve().parents[2]


def _deep_merge(base: dict[str, Any], override: Mapping[str, Any]) -> dict[str, Any]:
    merged = dict(base)
    for key, val in override.items():
        k = str(key)
        if isinstance(val, Mapping) and isinstance(merged.get(k), dict):
            merged[k] = _deep_merge(merged[k], val)
        else:
            merged[k] = val
    return merged


def _get_nested(data: Mapping[str, Any], *keys: str, default: Any = None) -> Any:
    cur: Any = data
    for key in keys:
        if not isinstance(cur, Mapping) or key not in cur:
            return default
        cur = cur[key]
    return cur if cur is not None else default


def _as_str(value: Any, default: str = "") -> str:
    if value is None:
        return default
    return str(value).strip()


def _as_bool(value: Any, default: bool = False) -> bool:
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    raw = str(value).strip().lower()
    if not raw:
        return default
    return raw in ("1", "true", "yes", "on")


def _as_int(value: Any, default: int) -> int:
    if value is None or isinstance(value, bool):
        return default
    try:
        raw = str(value).strip()
        return int(raw) if raw else default
    except ValueError:
        return default


def _split_csv(value: Any) -> list[str]:
    if value is None:
        return []
    if isinstance(value, (list, tuple, set)):
        return [str(item).strip() for item in value if str(item).strip()]
    return [item.strip() for item in str(value).split(",") if item.strip()]


def _resolve_config_path(spec: str, root: Path) -> Path | None:
    cleaned = spec.strip()
    if not cleaned:
        return None
    optional = cleaned.startswith("optional:")
    if optional:
        cleaned = cleaned[len("optional:") :].strip()
    if cleaned.startswith("file:"):
        parsed = urlsplit(cleaned)
        if parsed.scheme == "file" and (parsed.netloc or parsed.path.startswith("/")):
            raw_path = unquote(parsed.path)
            if os.name == "nt" and len(raw_path) >= 3 and raw_path[0] == "/" and raw_path[2] == ":":
                raw_path = raw_path[1:]
            p = Path(raw_path)
        else:
            p = Path(unquote(cleaned[len("file:") :]))
    else:
        p = Path(cleaned)
    if not p.is_absolute():
        p = (root / p).resolve()
    if not p.exists():
        if optional:
            return None
        raise FileNotFoundError(f"指定的部署配置文件不存在: {spec}")
    return p


def _load_yaml_documents(path: Path, active_profile: str) -> dict[str, Any]:
    merged: dict[str, Any] = {}
    docs = list(yaml.safe_load_all(path.read_text(encoding="utf-8")))
    for doc in docs:
        if not isinstance(doc, Mapping):
            continue
        on_profile = _get_nested(doc, "spring", "config", "activate", "on-profile")
        if on_profile is not None and _as_str(on_profile) != active_profile:
            continue
        merged = _deep_merge(merged, doc)
    return merged


@dataclass(frozen=True)
class DeploymentConfig:
    """解析后的完整部署配置快照（不含任何硬编码秘密）。"""

    active_profile: str
    is_local_profile: bool
    identity_mode: str
    db_jdbc_url: str
    db_username: str
    db_password: str
    credential_encryption_key: str | None
    http_allowed_origins: list[str] | None
    model_allowed_origins: list[str] | None
    vector_settings: KnowledgeVectorSettings
    docling_settings: DoclingSettings
    memory_vector_settings: MemoryVectorSettings
    gims_config: dict[str, str] | None
    investment_enum_item: str = "0"
    investment_project_code_type: int = 1
    userhub_config: dict[str, Any] = field(default_factory=dict)
    maintenance_accounts: dict[str, tuple[str, str]] = field(default_factory=dict)
    bootstrap_admin_user_id: str = "star"
    attachment_automation: dict[str, Any] = field(default_factory=dict)
    mims_base_url: str = ""
    files_backend: str = "database"
    file_storage_settings: FileStorageSettings = field(default_factory=FileStorageSettings)
    schedule_poll_enabled: bool = False
    raw: dict[str, Any] = field(default_factory=dict)

    def create_db_engine(self):
        """按 JDBC URL 与连接池配置创建 SQLAlchemy Engine，返回 (engine, schema, identity_mode)。"""
        if not self.db_jdbc_url:
            raise ValueError("未配置数据库连接地址 spring.datasource.url 或 NEWPLATFORM_DB_URL")
        url = urlsplit(self.db_jdbc_url.removeprefix("jdbc:"))
        query = parse_qs(url.query)
        options = {
            "host": url.hostname,
            "port": url.port or 5432,
            "database": url.path.lstrip("/"),
            "username": self.db_username,
            "password": self.db_password,
        }
        connect_args: dict[str, Any] = {"connect_timeout": 5}
        if "sslmode" in query:
            connect_args["sslmode"] = query["sslmode"][0]
        schema = query.get("currentSchema", ["public"])[0]
        max_pool = _as_int(
            _get_nested(self.raw, "spring", "datasource", "hikari", "maximum-pool-size"),
            12,
        )
        pool_size = max(2, min(max_pool, 12))
        max_overflow = max(0, max_pool - pool_size)
        engine = create_engine(
            URL.create("postgresql+psycopg", **options),
            connect_args=connect_args,
            pool_size=pool_size,
            max_overflow=max_overflow,
            pool_pre_ping=True,
        )
        return engine, schema, self.identity_mode


def _parse_maintenance_accounts(
    raw_cfg: Mapping[str, Any],
    identity_mode: str,
    admin_id: str,
    env: Mapping[str, str],
) -> dict[str, tuple[str, str]]:
    """严格对齐 MaintenanceLoginController.java 解析应急维护登录账户表。"""
    import logging
    import re

    hex256 = re.compile(r"^[0-9a-f]{64}$")

    def _valid_digest_or_ref(val: str) -> bool:
        return bool(hex256.match(val)) or (val.startswith("DB:") and bool(val[3:].strip()))

    enabled = identity_mode == "disabled"
    maint_node = _get_nested(raw_cfg, "platform", "maintenance-login", default={}) or {}
    if not isinstance(maint_node, Mapping):
        maint_node = {}

    admin_sha = _as_str(
        env.get("NEWPLATFORM_MAINTENANCE_PASSWORD_SHA256")
        or maint_node.get("password-sha256")
    )
    configured: dict[str, tuple[str, str]] = {}
    if enabled and _valid_digest_or_ref(admin_sha):
        configured[admin_id] = (admin_id, admin_sha)
    elif admin_sha and enabled:
        logging.getLogger(__name__).warning(
            "maintenance_login_config outcome=DISABLED identityMode=%s errorCode=MAINTENANCE_LOGIN_CONFIG_INVALID",
            identity_mode,
        )
    elif admin_sha and not _valid_digest_or_ref(admin_sha):
        logging.getLogger(__name__).warning(
            "maintenance_login_config outcome=DISABLED identityMode=%s errorCode=MAINTENANCE_LOGIN_CONFIG_INVALID",
            identity_mode,
        )

    if enabled:
        accounts_node = maint_node.get("accounts")
        if isinstance(accounts_node, Mapping):
            for name, settings in accounts_node.items():
                acc_name = str(name or "")
                if not isinstance(settings, Mapping):
                    continue
                user_id = _as_str(settings.get("user-id") if "user-id" in settings else settings.get("userId"))
                digest = _as_str(
                    settings.get("password-sha256")
                    if "password-sha256" in settings
                    else settings.get("passwordSha256")
                )
                if (
                    not acc_name.strip()
                    or acc_name == admin_id
                    or not user_id
                    or user_id == admin_id
                    or user_id.startswith("api-key:")
                    or not _valid_digest_or_ref(digest)
                ):
                    logging.getLogger(__name__).warning(
                        "maintenance_login_config outcome=DISABLED errorCode=MAINTENANCE_LOGIN_ACCOUNT_INVALID"
                    )
                    continue
                configured[acc_name] = (user_id, digest)
    return configured


def load_deployment_config(
    *,
    env: Mapping[str, str] | None = None,
    project_root: Path | None = None,
) -> DeploymentConfig:
    """加载并合并 YAML 部署配置与环境变量。"""
    src = os.environ if env is None else env
    root = project_root or PROJECT_ROOT
    raw_profiles = _as_str(src.get("NEWPLATFORM_PROFILE") or src.get("SPRING_PROFILES_ACTIVE"), "local")
    profiles = [p.strip() for p in raw_profiles.split(",") if p.strip()] or ["local"]
    active_profile = profiles[-1]
    is_local_profile = ("local" in profiles) and ("prod" not in profiles)

    explicit_loc = _as_str(src.get("NEWPLATFORM_CONFIG_FILE") or src.get("SPRING_CONFIG_LOCATION"))
    merged: dict[str, Any] = {}
    if explicit_loc:
        for part in explicit_loc.split(","):
            resolved_path = _resolve_config_path(part, root)
            if resolved_path is not None:
                merged = _deep_merge(merged, _load_yaml_documents(resolved_path, active_profile))
    else:
        config_dir = root / "config"
        candidates = [
            config_dir / "application-common.yml",
            config_dir / f"application-{active_profile}.yml",
            config_dir / "credentials.local.yml",
        ]
        for path in candidates:
            if path.exists():
                merged = _deep_merge(merged, _load_yaml_documents(path, active_profile))

    mode = _as_str(
        src.get("NEWPLATFORM_IDENTITY_MODE"),
        _as_str(_get_nested(merged, "platform", "identity-mode"), "disabled"),
    )
    if mode not in ("simulated", "disabled"):
        raise ValueError("NEWPLATFORM_IDENTITY_MODE 必须是 simulated 或 disabled")

    db_url = _as_str(
        src.get("NEWPLATFORM_DB_URL"),
        _as_str(_get_nested(merged, "spring", "datasource", "url")),
    )
    db_user = _as_str(
        src.get("POSTGRES_USER"),
        _as_str(_get_nested(merged, "spring", "datasource", "username")),
    )
    db_password = (
        src["POSTGRES_PASSWORD"]
        if "POSTGRES_PASSWORD" in src
        else str(_get_nested(merged, "spring", "datasource", "password", default="") or "")
    )

    enc_key = _as_str(
        src.get("NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY"),
        _as_str(_get_nested(merged, "platform", "credentials", "encryption-key")),
    ) or None

    http_origins_list = _split_csv(src.get("NEWPLATFORM_HTTP_ALLOWED_ORIGINS")) or _split_csv(
        _get_nested(merged, "platform", "http-requests", "allowed-origins")
    )
    http_allowed_origins = http_origins_list or None

    model_origins_list = _split_csv(src.get("NEWPLATFORM_MODEL_ALLOWED_ORIGINS")) or _split_csv(
        _get_nested(merged, "platform", "models", "allowed-origins")
    )
    model_allowed_origins = model_origins_list or None

    # 知识库默认向量连接配置
    vec_node = _get_nested(merged, "platform", "knowledge", "vector", default={}) or {}
    if not isinstance(vec_node, Mapping):
        vec_node = {}
    vec_type = _as_str(src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_TYPE"), _as_str(vec_node.get("type"), "QDRANT"))
    vec_url = _as_str(
        src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_URL") or src.get("NEWPLATFORM_QDRANT_URL"),
        _as_str(vec_node.get("url")),
    )
    vec_api_key = (
        src["NEWPLATFORM_KNOWLEDGE_VECTOR_API_KEY"]
        if "NEWPLATFORM_KNOWLEDGE_VECTOR_API_KEY" in src
        else str(vec_node.get("api-key") or "")
    )
    vec_cred_ref = _as_str(
        src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_CREDENTIAL_REF"),
        _as_str(vec_node.get("credential-ref")),
    )
    vec_user = _as_str(
        src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_USERNAME"),
        _as_str(vec_node.get("username")),
    )
    vec_pass = (
        src["NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD"]
        if "NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD" in src
        else str(vec_node.get("password") or "")
    )
    vector_settings = KnowledgeVectorSettings(
        default_type=vec_type,
        default_url=vec_url,
        default_api_key=vec_api_key,
        default_credential_ref=vec_cred_ref,
        default_username=vec_user,
        default_password=vec_pass,
    )

    # Docling 解析配置
    doc_node = _get_nested(merged, "platform", "knowledge", "docling", default={}) or {}
    if not isinstance(doc_node, Mapping):
        doc_node = {}
    raw_langs = src.get("NEWPLATFORM_DOCLING_OCR_LANG")
    if raw_langs is not None:
        ocr_langs = tuple(_split_csv(raw_langs))
    else:
        ocr_langs = tuple(_split_csv(doc_node.get("ocr-lang")))
    docling_settings = DoclingSettings(
        base_url=_as_str(src.get("NEWPLATFORM_DOCLING_BASE_URL"), _as_str(doc_node.get("base-url"))),
        api_key=(
            src["NEWPLATFORM_DOCLING_API_KEY"]
            if "NEWPLATFORM_DOCLING_API_KEY" in src
            else str(doc_node.get("api-key") or "")
        ),
        request_timeout_seconds=_as_int(
            src.get("NEWPLATFORM_DOCLING_REQUEST_TIMEOUT_SECONDS", doc_node.get("request-timeout-seconds")),
            60,
        ),
        poll_interval_millis=_as_int(
            src.get("NEWPLATFORM_DOCLING_POLL_INTERVAL_MILLIS", doc_node.get("poll-interval-millis")),
            2000,
        ),
        document_timeout=_as_int(
            src.get("NEWPLATFORM_DOCLING_DOCUMENT_TIMEOUT", doc_node.get("document-timeout")),
            900,
        ),
        do_ocr=_as_bool(
            src.get("NEWPLATFORM_DOCLING_DO_OCR", doc_node.get("do-ocr")),
            True,
        ),
        force_ocr=_as_bool(
            src.get("NEWPLATFORM_DOCLING_FORCE_OCR", doc_node.get("force-ocr")),
            False,
        ),
        ocr_preset=_as_str(src.get("NEWPLATFORM_DOCLING_OCR_PRESET"), _as_str(doc_node.get("ocr-preset"), "auto")),
        ocr_lang=ocr_langs,
        do_table_structure=_as_bool(
            src.get("NEWPLATFORM_DOCLING_DO_TABLE_STRUCTURE", doc_node.get("do-table-structure")),
            True,
        ),
        table_mode=_as_str(src.get("NEWPLATFORM_DOCLING_TABLE_MODE"), _as_str(doc_node.get("table-mode"), "accurate")),
    )

    # 个人长期记忆向量配置
    mem_node = _get_nested(merged, "platform", "memory", default={}) or {}
    if not isinstance(mem_node, Mapping):
        mem_node = {}
    memory_vector_settings = MemoryVectorSettings(
        embedding_model_id=_as_str(
            src.get("NEWPLATFORM_MEMORY_EMBEDDING_MODEL_ID"),
            _as_str(mem_node.get("embedding-model-id")),
        ),
        qdrant_url=_as_str(
            src.get("NEWPLATFORM_MEMORY_QDRANT_URL"),
            _as_str(mem_node.get("qdrant-url")),
        ),
        qdrant_credential_ref=_as_str(
            src.get("NEWPLATFORM_MEMORY_QDRANT_CREDENTIAL_REF"),
            _as_str(mem_node.get("qdrant-credential-ref")),
        ),
    )

    # GIMS / 投资平台外部 API 配置
    ext_node = _get_nested(merged, "agent", "external-api", default={}) or {}
    if not isinstance(ext_node, Mapping):
        ext_node = {}
    gims_base = _as_str(
        src.get("NEWPLATFORM_GIMS_BASE_URL") or src.get("NEWPLATFORM_GIMS_ORIGIN"),
        _as_str(ext_node.get("base-url")),
    )
    gims_ak = _as_str(src.get("NEWPLATFORM_GIMS_AK") or src.get("EXTERNAL_API_AK"), _as_str(ext_node.get("ak")))
    gims_sk = _as_str(src.get("NEWPLATFORM_GIMS_SK") or src.get("EXTERNAL_API_SK"), _as_str(ext_node.get("sk")))
    gims_config = {"baseUrl": gims_base, "ak": gims_ak, "sk": gims_sk} if (gims_base or gims_ak or gims_sk) else None

    inv_perm_node = _get_nested(merged, "platform", "investment-permission", default={}) or {}
    if not isinstance(inv_perm_node, Mapping):
        inv_perm_node = {}
    inv_enum = _as_str(
        src.get("NEWPLATFORM_INVESTMENT_ENUM_ITEM"),
        _as_str(inv_perm_node.get("enum-item"), "0"),
    ) or "0"
    if inv_enum not in ("0", "1", "2"):
        raise ValueError("投资项目权限 enumItem 仅支持0、1、2")
    inv_code_type = _as_int(
        src.get("NEWPLATFORM_INVESTMENT_PROJECT_CODE_TYPE", inv_perm_node.get("project-code-type")),
        1,
    )

    # UserHub 企业用户中心配置
    uh_node = _get_nested(merged, "platform", "userhub", default={}) or {}
    if not isinstance(uh_node, Mapping):
        uh_node = {}
    userhub_config = {
        "baseUrl": _as_str(src.get("NEWPLATFORM_USERHUB_BASE_URL"), _as_str(uh_node.get("base-url"))),
        "authentication": _as_str(
            src.get("NEWPLATFORM_USERHUB_AUTHENTICATION"),
            _as_str(uh_node.get("authentication"), "bearer"),
        ).lower()
        or "bearer",
        "credentialRef": _as_str(
            src.get("NEWPLATFORM_USERHUB_CREDENTIAL_REF"),
            _as_str(uh_node.get("credential-ref")),
        ),
        "departmentSyncCron": _as_str(uh_node.get("department-sync-cron"), "0 0 2 * * *"),
        "departmentSyncZone": _as_str(uh_node.get("department-sync-zone"), "Asia/Shanghai"),
    }

    bootstrap_admin = _as_str(_get_nested(merged, "platform", "bootstrap-admin-user-id"), "star") or "star"
    maintenance_accounts = _parse_maintenance_accounts(merged, mode, "star", src)

    # 附件自动同步配置
    att_node = _get_nested(merged, "platform", "knowledge", "attachment-automation", default={}) or {}
    attachment_automation = dict(att_node) if isinstance(att_node, Mapping) else {}
    mims_base_url = _as_str(src.get("NEWPLATFORM_MIMS_BASE_URL"),
                           _as_str(_get_nested(merged, "platform", "mims", "base-url")))

    files_node = _get_nested(merged, "platform", "files", default={}) or {}
    if not isinstance(files_node, Mapping):
        files_node = {}
    s3_node = files_node.get("s3") if isinstance(files_node.get("s3"), Mapping) else {}
    files_backend = _as_str(
        src.get("NEWPLATFORM_FILES_BACKEND"),
        _as_str(files_node.get("backend"), "database"),
    ).lower()
    file_storage_settings = FileStorageSettings(
        backend=files_backend,
        s3_endpoint=_as_str(src.get("NEWPLATFORM_FILES_S3_ENDPOINT"), _as_str(s3_node.get("endpoint"))),
        s3_region=_as_str(src.get("NEWPLATFORM_FILES_S3_REGION"), _as_str(s3_node.get("region"), "us-east-1")),
        s3_bucket=_as_str(src.get("NEWPLATFORM_FILES_S3_BUCKET"), _as_str(s3_node.get("bucket"))),
        s3_prefix=_as_str(src.get("NEWPLATFORM_FILES_S3_PREFIX"), _as_str(s3_node.get("prefix"), "newplatform/")),
        s3_path_style=_as_bool(
            src.get("NEWPLATFORM_FILES_S3_PATH_STYLE", s3_node.get("path-style")),
            True,
        ),
        s3_access_key_credential_ref=_as_str(
            src.get("NEWPLATFORM_FILES_S3_ACCESS_KEY_CREDENTIAL_REF"),
            _as_str(s3_node.get("access-key-credential-ref")),
        ),
        s3_secret_key_credential_ref=_as_str(
            src.get("NEWPLATFORM_FILES_S3_SECRET_KEY_CREDENTIAL_REF"),
            _as_str(s3_node.get("secret-key-credential-ref")),
        ),
    )

    sched_env = src.get("NEWPLATFORM_SCHEDULE_POLL_ENABLED")
    if sched_env is not None:
        schedule_poll_enabled = _as_bool(sched_env, False)
    else:
        schedule_poll_enabled = _as_bool(_get_nested(merged, "platform", "schedules", "poll-enabled"), False)

    return DeploymentConfig(
        active_profile=active_profile,
        is_local_profile=is_local_profile,
        identity_mode=mode,
        db_jdbc_url=db_url,
        db_username=db_user,
        db_password=db_password,
        credential_encryption_key=enc_key,
        http_allowed_origins=http_allowed_origins,
        model_allowed_origins=model_allowed_origins,
        vector_settings=vector_settings,
        docling_settings=docling_settings,
        memory_vector_settings=memory_vector_settings,
        gims_config=gims_config,
        investment_enum_item=inv_enum,
        investment_project_code_type=inv_code_type,
        userhub_config=userhub_config,
        maintenance_accounts=maintenance_accounts,
        bootstrap_admin_user_id=bootstrap_admin,
        attachment_automation=attachment_automation,
        mims_base_url=mims_base_url,
        files_backend=files_backend,
        file_storage_settings=file_storage_settings,
        schedule_poll_enabled=schedule_poll_enabled,
        raw=merged,
    )
