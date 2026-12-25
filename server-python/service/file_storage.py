"""S3/MinIO 与数据库双后端原件存储服务（对齐 FileStorageService.java / S3FileStorage.java / FileService.java）。

- 纯标准库 + httpx 实现 AWS Signature V4 (AWS4-HMAC-SHA256)，不引入重依赖；
- 每个文件在 file_object / file_write_job 中冻结自己的存储位置与凭证引用，切换默认后端不影响历史读取；
- 写入后强制按同一冻结引用重新读取校验大小与 SHA-256，不以 ETag 替代完整性验证。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from hashlib import sha256
import hmac
import re
from typing import Any, Callable, Mapping
from urllib.parse import quote, urlsplit
from uuid import uuid4

import httpx
from sqlalchemy import text

from repository.bootstrap import lock
from repository.package_files import read_content, store_content
from service.local_session import SessionError

_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_XML_ERROR_CODE_RE = re.compile(r"<Code>\s*([^<\s]+)\s*</Code>")


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _normalize_prefix(prefix: str | None) -> str:
    cleaned = (prefix or "").strip().strip("/")
    return f"{cleaned}/" if cleaned else ""


@dataclass(frozen=True)
class StorageReference:
    """单个文件冻结的存储定位与凭证引用（与 Java StorageReference 字段完全一致）。"""

    backend: str = "database"
    endpoint: str = ""
    region: str = ""
    bucket: str = ""
    key: str = ""
    path_style: bool = False
    access_key_credential_ref: str = ""
    secret_key_credential_ref: str = ""

    @classmethod
    def database(cls, file_id: str) -> "StorageReference":
        return cls(backend="database", key=file_id)

    def validate_s3(self) -> None:
        if not self.bucket.strip() or not self.key.strip() or not self.region.strip():
            raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储bucket、region或对象引用未配置")
        if self.endpoint.strip():
            parsed = urlsplit(self.endpoint.strip())
            if (
                parsed.scheme not in ("http", "https")
                or not parsed.hostname
                or parsed.username is not None
                or parsed.password is not None
                or parsed.query
                or parsed.fragment
            ):
                raise SessionError(400, "VALIDATION_FAILED", "S3文件存储endpoint必须为不含凭证的HTTP(S)地址")


@dataclass(frozen=True)
class FileStorageSettings:
    """部署配置中 platform.files.* 的解析结果。"""

    backend: str = "database"
    s3_endpoint: str = ""
    s3_region: str = "us-east-1"
    s3_bucket: str = ""
    s3_prefix: str = "newplatform/"
    s3_path_style: bool = True
    s3_access_key_credential_ref: str = ""
    s3_secret_key_credential_ref: str = ""

    def __post_init__(self) -> None:
        backend = (self.backend or "database").strip().lower()
        if backend not in ("database", "s3"):
            raise SessionError(400, "VALIDATION_FAILED", "不支持的文件存储后端")
        object.__setattr__(self, "backend", backend)
        object.__setattr__(self, "s3_endpoint", (self.s3_endpoint or "").strip().rstrip("/"))
        object.__setattr__(self, "s3_region", (self.s3_region or "us-east-1").strip() or "us-east-1")
        object.__setattr__(self, "s3_bucket", (self.s3_bucket or "").strip())
        object.__setattr__(self, "s3_prefix", _normalize_prefix(self.s3_prefix))
        object.__setattr__(self, "s3_path_style", bool(self.s3_path_style))
        object.__setattr__(self, "s3_access_key_credential_ref", (self.s3_access_key_credential_ref or "").strip())
        object.__setattr__(self, "s3_secret_key_credential_ref", (self.s3_secret_key_credential_ref or "").strip())


def _hmac_sha256(key: bytes, message: str) -> bytes:
    return hmac.new(key, message.encode("utf-8"), sha256).digest()


def _sign_s3_request(
    *,
    method: str,
    url: str,
    region: str,
    access_key: str,
    secret_key: str,
    payload: bytes,
    extra_headers: Mapping[str, str] | None = None,
    now: datetime | None = None,
) -> dict[str, str]:
    """按 AWS Signature Version 4 生成 S3 兼容请求头。"""
    ts = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    amz_date = ts.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = ts.strftime("%Y%m%d")
    parsed = urlsplit(url)
    host = parsed.netloc
    canonical_uri = "/".join(quote(seg, safe="-_.~") for seg in (parsed.path or "/").split("/"))
    if not canonical_uri.startswith("/"):
        canonical_uri = "/" + canonical_uri
    payload_hash = sha256(payload).hexdigest()

    headers: dict[str, str] = {
        "host": host,
        "x-amz-content-sha256": payload_hash,
        "x-amz-date": amz_date,
    }
    for k, v in (extra_headers or {}).items():
        lk = k.strip().lower()
        if lk and v is not None:
            headers[lk] = str(v).strip()

    sorted_keys = sorted(headers.keys())
    canonical_headers = "".join(f"{k}:{headers[k]}\n" for k in sorted_keys)
    signed_headers = ";".join(sorted_keys)
    canonical_request = "\n".join(
        (method.upper(), canonical_uri, parsed.query or "", canonical_headers, signed_headers, payload_hash)
    )
    credential_scope = f"{date_stamp}/{region}/s3/aws4_request"
    string_to_sign = "\n".join(
        ("AWS4-HMAC-SHA256", amz_date, credential_scope, sha256(canonical_request.encode("utf-8")).hexdigest())
    )
    k_date = _hmac_sha256(("AWS4" + secret_key).encode("utf-8"), date_stamp)
    k_region = _hmac_sha256(k_date, region)
    k_service = _hmac_sha256(k_region, "s3")
    k_signing = _hmac_sha256(k_service, "aws4_request")
    signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), sha256).hexdigest()

    out = {k: v for k, v in headers.items() if k != "host"}
    out["Authorization"] = (
        f"AWS4-HMAC-SHA256 Credential={access_key}/{credential_scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )
    return out


def _s3_object_url(ref: StorageReference) -> str:
    endpoint = ref.endpoint.strip().rstrip("/") if ref.endpoint.strip() else f"https://s3.{ref.region}.amazonaws.com"
    parsed = urlsplit(endpoint)
    encoded_key = "/".join(quote(part, safe="-_.~") for part in ref.key.lstrip("/").split("/"))
    encoded_bucket = quote(ref.bucket, safe="-_.~")
    base_path = (parsed.path or "").rstrip("/")
    if ref.path_style:
        return f"{parsed.scheme}://{parsed.netloc}{base_path}/{encoded_bucket}/{encoded_key}"
    return f"{parsed.scheme}://{encoded_bucket}.{parsed.netloc}{base_path}/{encoded_key}"


def _s3_error(status: int) -> SessionError:
    if status == 404:
        return SessionError(404, "NO_DATA", "S3文件对象或bucket不存在")
    if status in (401, 403):
        return SessionError(502, "FILE_STORAGE_FAILED", "S3文件存储拒绝访问")
    return SessionError(502, "DOWNSTREAM_UNAVAILABLE", f"S3文件存储返回失败，HTTP状态={status}")


def _s3_error_code(body: bytes) -> str:
    match = _XML_ERROR_CODE_RE.search(body.decode("utf-8", errors="ignore"))
    return match.group(1) if match else ""


class S3FileStorage:
    """S3/MinIO 兼容对象存储客户端（对齐 S3FileStorage.java）。"""

    def __init__(
        self,
        secret_resolver: Callable[[str], str] | None = None,
        *,
        http_client: httpx.Client | None = None,
        timeout: float = 45.0,
    ) -> None:
        self._secret_resolver = secret_resolver
        self._http_client = http_client
        self._timeout = timeout

    def _credentials(self, ref: StorageReference) -> tuple[str, str]:
        ref.validate_s3()
        if not ref.access_key_credential_ref or not ref.secret_key_credential_ref:
            raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储凭证引用未配置")
        if self._secret_resolver is None:
            raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储凭证解析器未配置")
        access = (self._secret_resolver(ref.access_key_credential_ref) or "").strip()
        secret = (self._secret_resolver(ref.secret_key_credential_ref) or "").strip()
        if not access or not secret:
            raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "S3文件存储凭证引用未配置")
        return access, secret

    def _client(self) -> tuple[httpx.Client, bool]:
        if self._http_client is not None:
            return self._http_client, False
        return httpx.Client(timeout=self._timeout, trust_env=False, follow_redirects=False), True

    def write(self, ref: StorageReference, content: bytes, mime_type: str, digest: str) -> None:
        access, secret = self._credentials(ref)
        url = _s3_object_url(ref)
        headers = _sign_s3_request(
            method="PUT",
            url=url,
            region=ref.region,
            access_key=access,
            secret_key=secret,
            payload=content,
            extra_headers={"content-type": mime_type or "application/octet-stream", "x-amz-meta-sha256": digest},
        )
        client, owns = self._client()
        try:
            resp = client.put(url, content=content, headers=headers)
            if resp.status_code not in (200, 201, 204):
                raise _s3_error(resp.status_code)
        except SessionError:
            raise
        except httpx.HTTPError:
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "S3文件写入连接失败") from None
        finally:
            if owns:
                client.close()

    def write_migration(self, ref: StorageReference, content: bytes, mime_type: str, digest: str) -> None:
        """迁移原件采用条件创建（If-None-Match: *），随后强制回读核验字节与摘要。"""
        access, secret = self._credentials(ref)
        url = _s3_object_url(ref)
        client, owns = self._client()
        try:
            for attempt in range(2):
                headers = _sign_s3_request(
                    method="PUT",
                    url=url,
                    region=ref.region,
                    access_key=access,
                    secret_key=secret,
                    payload=content,
                    extra_headers={
                        "content-type": mime_type or "application/octet-stream",
                        "x-amz-meta-sha256": digest,
                        "if-none-match": "*",
                    },
                )
                resp = client.put(url, content=content, headers=headers)
                if resp.status_code in (200, 201, 204, 412):
                    break
                if attempt == 0 and resp.status_code == 409 and _s3_error_code(resp.content) == "ConditionalRequestConflict":
                    continue
                raise _s3_error(resp.status_code)
        except SessionError:
            raise
        except httpx.HTTPError:
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "S3文件迁移写入连接失败") from None
        finally:
            if owns:
                client.close()
        self.read_bytes(ref, len(content), digest)

    def read_bytes(self, ref: StorageReference, expected_size: int, expected_sha256: str) -> bytes:
        """按冻结引用下载并流式核验长度与 SHA-256。"""
        access, secret = self._credentials(ref)
        url = _s3_object_url(ref)
        headers = _sign_s3_request(
            method="GET",
            url=url,
            region=ref.region,
            access_key=access,
            secret_key=secret,
            payload=b"",
        )
        client, owns = self._client()
        try:
            with client.stream("GET", url, headers=headers) as resp:
                if resp.status_code != 200:
                    resp.read()
                    raise _s3_error(resp.status_code)
                raw_len = resp.headers.get("content-length")
                if raw_len is None or not raw_len.isdigit() or int(raw_len) != expected_size:
                    raise SessionError(502, "FILE_INTEGRITY_FAILED", "S3文件实际大小与元数据不一致")
                buf = bytearray()
                for chunk in resp.iter_bytes(65536):
                    buf.extend(chunk)
                    if len(buf) > expected_size:
                        raise SessionError(502, "FILE_INTEGRITY_FAILED", "S3文件实际大小超过元数据")
            data = bytes(buf)
            if len(data) != expected_size or sha256(data).hexdigest() != expected_sha256:
                raise SessionError(502, "FILE_INTEGRITY_FAILED", "S3文件实际大小或SHA-256与元数据不一致")
            return data
        except SessionError:
            raise
        except httpx.HTTPError:
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "S3文件读取连接失败") from None
        finally:
            if owns:
                client.close()


class FileStorageService:
    """统一文件存储门面：新文件走默认后端，历史读取走冻结元数据。"""

    def __init__(
        self,
        settings: FileStorageSettings | None = None,
        *,
        secret_resolver: Callable[[str], str] | None = None,
        http_client: httpx.Client | None = None,
    ) -> None:
        self.settings = settings or FileStorageSettings()
        self.s3 = S3FileStorage(secret_resolver, http_client=http_client)

    @property
    def backend(self) -> str:
        return self.settings.backend

    def new_reference(self, file_id: str) -> StorageReference:
        if self.settings.backend == "database":
            return StorageReference.database(file_id)
        ref = StorageReference(
            backend="s3",
            endpoint=self.settings.s3_endpoint,
            region=self.settings.s3_region,
            bucket=self.settings.s3_bucket,
            key=self.settings.s3_prefix + file_id,
            path_style=self.settings.s3_path_style,
            access_key_credential_ref=self.settings.s3_access_key_credential_ref,
            secret_key_credential_ref=self.settings.s3_secret_key_credential_ref,
        )
        ref.validate_s3()
        return ref

    def write(self, db, ref: StorageReference, content: bytes, mime_type: str, digest: str) -> None:
        if ref.backend == "database":
            store_content(db, "file", {ref.key: content})
            return
        if ref.backend == "s3":
            self.s3.write(ref, content, mime_type, digest)
            self.s3.read_bytes(ref, len(content), digest)
            return
        raise SessionError(400, "VALIDATION_FAILED", "不支持的文件存储后端")

    def write_migration(self, db, ref: StorageReference, content: bytes, mime_type: str, digest: str) -> None:
        if ref.backend == "s3":
            self.s3.write_migration(ref, content, mime_type, digest)
            return
        self.write(db, ref, content, mime_type, digest)

    def read_bytes(self, db, ref: StorageReference, expected_size: int, expected_sha256: str) -> bytes:
        if ref.backend == "database":
            content = read_content(db, "file", ref.key)
            if content is None:
                raise SessionError(404, "CONTENT_NOT_FOUND", "数据库正文不存在")
            raw = bytes(content.content)
            digest = sha256(raw).hexdigest()
            if len(raw) != content.size_bytes or digest != content.sha256:
                raise SessionError(500, "CONTENT_INTEGRITY_FAILED", "数据库正文大小或SHA-256校验失败")
            if len(raw) != expected_size or digest != expected_sha256:
                raise SessionError(409, "FILE_INTEGRITY_FAILED", "文件内容完整性校验失败")
            return raw
        if ref.backend == "s3":
            return self.s3.read_bytes(ref, expected_size, expected_sha256)
        raise SessionError(503, "FILE_STORAGE_UNAVAILABLE", f"不支持的文件存储后端: {ref.backend}")


def load_file_record(db, file_id: str) -> dict[str, Any] | None:
    """读取完整 file_object 记录（含 S3 冻结引用列）及个人显示名。"""
    row = db.execute(
        text(
            """
            SELECT f.id, f.owner_principal_id, f.name, f.mime_type, f.sha256, f.size_bytes,
                   f.storage_backend, f.endpoint, f.region, f.bucket, f.object_key, f.path_style,
                   f.access_key_credential_ref, f.secret_key_credential_ref,
                   f.category, f.run_id, f.file_created_at_iso, f.created_at,
                   p.display_name
            FROM newplatform.file_object f
            LEFT JOIN newplatform.file_personal_entry p
              ON p.file_id = f.id AND p.owner_principal_id = f.owner_principal_id AND p.status_cd = 'VALID'
            WHERE f.id = :id AND f.status_cd = 'VALID'
            """
        ),
        {"id": file_id},
    ).mappings().first()
    return dict(row) if row is not None else None


def reference_from_row(file_row: Mapping[str, Any]) -> StorageReference:
    """从 file_object / file_write_job 记录还原冻结的 StorageReference。"""
    return StorageReference(
        backend=str(file_row.get("storage_backend") or "database"),
        endpoint=str(file_row.get("endpoint") or ""),
        region=str(file_row.get("region") or ""),
        bucket=str(file_row.get("bucket") or ""),
        key=str(file_row.get("object_key") or file_row.get("id") or ""),
        path_style=bool(file_row.get("path_style")),
        access_key_credential_ref=str(file_row.get("access_key_credential_ref") or ""),
        secret_key_credential_ref=str(file_row.get("secret_key_credential_ref") or ""),
    )


def read_file_bytes(
    db,
    file_row: Mapping[str, Any],
    *,
    file_storage: FileStorageService | None = None,
    content_loader: Callable[[Any, str, str], Any] | None = None,
) -> bytes:
    """按文件行冻结的后端读取并校验原件字节（兼容 database 与 s3）。"""
    ref = reference_from_row(file_row)
    expected_size = int(file_row["size_bytes"])
    expected_sha256 = str(file_row["sha256"])
    if ref.backend == "database" and content_loader is not None:
        content = content_loader(db, "file", ref.key)
        if content is None:
            raise SessionError(404, "CONTENT_NOT_FOUND", "数据库正文不存在")
        raw = bytes(content.content)
        digest = sha256(raw).hexdigest()
        if len(raw) != content.size_bytes or digest != content.sha256:
            raise SessionError(500, "CONTENT_INTEGRITY_FAILED", "数据库正文大小或SHA-256校验失败")
        if len(raw) != expected_size or digest != expected_sha256:
            raise SessionError(409, "FILE_INTEGRITY_FAILED", "文件内容完整性校验失败")
        return raw
    storage = file_storage or FileStorageService()
    return storage.read_bytes(db, ref, expected_size, expected_sha256)


def _nullable(value: str) -> str | None:
    cleaned = (value or "").strip()
    return cleaned if cleaned else None


def _insert_file_object(
    db,
    *,
    file_id: str,
    owner_id: str,
    name: str,
    size_bytes: int,
    mime_type: str,
    digest: str,
    category: str,
    ref: StorageReference,
    created_at_iso: str,
) -> None:
    db.execute(
        text(
            """
            INSERT INTO newplatform.file_object
                (id, owner_principal_id, name, size_bytes, mime_type, sha256, category,
                 storage_backend, endpoint, region, bucket, object_key, path_style,
                 access_key_credential_ref, secret_key_credential_ref, file_created_at_iso,
                 created_at, updated_at)
            VALUES
                (:id, :owner, :name, :size, :mime, :sha, :category,
                 :backend, :endpoint, :region, :bucket, :key, :path_style,
                 :ak_ref, :sk_ref, :created_iso, now(), now())
            """
        ),
        {
            "id": file_id,
            "owner": owner_id,
            "name": name,
            "size": size_bytes,
            "mime": mime_type,
            "sha": digest,
            "category": category,
            "backend": ref.backend,
            "endpoint": _nullable(ref.endpoint),
            "region": _nullable(ref.region),
            "bucket": _nullable(ref.bucket),
            "key": ref.key,
            "path_style": bool(ref.path_style),
            "ak_ref": _nullable(ref.access_key_credential_ref),
            "sk_ref": _nullable(ref.secret_key_credential_ref),
            "created_iso": created_at_iso,
        },
    )


def _insert_personal_placement(
    db,
    *,
    file_id: str,
    owner_id: str,
    display_name: str,
    folder_segments: list[str],
    created_at_iso: str,
) -> None:
    parent = None
    for seg in folder_segments:
        current = db.execute(
            text(
                """
                SELECT id FROM newplatform.file_folder
                WHERE owner_principal_id = :owner
                  AND parent_folder_id IS NOT DISTINCT FROM CAST(:parent AS varchar)
                  AND name = :name AND status_cd = 'VALID'
                """
            ),
            {"owner": owner_id, "parent": parent, "name": seg},
        ).scalar()
        if current is None:
            current = str(uuid4())
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.file_folder
                        (id, owner_principal_id, parent_folder_id, name, created_at, updated_at)
                    VALUES (:id, :owner, :parent, :name, now(), now())
                    """
                ),
                {"id": current, "owner": owner_id, "parent": parent, "name": seg},
            )
        parent = current
    db.execute(
        text(
            """
            INSERT INTO newplatform.file_personal_entry
                (id, file_id, owner_principal_id, folder_id, display_name, placement_lifecycle,
                 placement_updated_at_iso, created_at, updated_at)
            VALUES (:id, :id, :owner, :parent, :name, 'ACTIVE', :created_iso, now(), now())
            ON CONFLICT (id) DO NOTHING
            """
        ),
        {"id": file_id, "owner": owner_id, "parent": parent, "name": display_name, "created_iso": created_at_iso},
    )


def _stage_write_job(
    db,
    *,
    file_id: str,
    owner_id: str,
    name: str,
    mime_type: str,
    category: str,
    digest: str,
    size_bytes: int,
    ref: StorageReference,
    created_at_iso: str,
    relative_path: str | None = None,
) -> None:
    db.execute(
        text(
            """
            INSERT INTO newplatform.file_write_job
                (id, target_file_id, owner_principal_id, file_name, mime_type, file_category,
                 file_created_at, relative_upload_path, job_status, expected_sha256, expected_size,
                 storage_backend, endpoint, region, bucket, object_key, path_style,
                 access_key_credential_ref, secret_key_credential_ref, file_created_at_iso,
                 created_at, updated_at)
            VALUES
                (:id, :id, :owner, :name, :mime, :category,
                 now(), :rel, 'STAGED', :sha, :size,
                 :backend, :endpoint, :region, :bucket, :key, :path_style,
                 :ak_ref, :sk_ref, :created_iso, now(), now())
            """
        ),
        {
            "id": file_id,
            "owner": owner_id,
            "name": name,
            "mime": mime_type,
            "category": category,
            "rel": relative_path,
            "sha": digest,
            "size": size_bytes,
            "backend": ref.backend,
            "endpoint": _nullable(ref.endpoint),
            "region": _nullable(ref.region),
            "bucket": _nullable(ref.bucket),
            "key": ref.key,
            "path_style": bool(ref.path_style),
            "ak_ref": _nullable(ref.access_key_credential_ref),
            "sk_ref": _nullable(ref.secret_key_credential_ref),
            "created_iso": created_at_iso,
        },
    )


def _update_write_job_state(
    engine,
    file_id: str,
    status: str,
    *,
    linked_file_id: str | None = None,
    error_code: str = "",
    error_message: str = "",
) -> None:
    with engine.begin() as db:
        db.execute(
            text(
                """
                UPDATE newplatform.file_write_job
                SET job_status = :status,
                    file_id = COALESCE(:fid, file_id),
                    error_code = :code,
                    error_message = :msg,
                    state_updated_at_iso = :updated_iso,
                    row_version = row_version + 1,
                    updated_at = now()
                WHERE id = :id
                """
            ),
            {
                "id": file_id,
                "status": status,
                "fid": linked_file_id,
                "code": _nullable(error_code),
                "msg": _nullable(error_message),
                "updated_iso": _now_iso(),
            },
        )


def persist_uploaded_file(
    engine,
    actor: Mapping[str, Any],
    metadata: Mapping[str, Any],
    folder: list[str],
    content: bytes,
    *,
    file_storage: FileStorageService | None = None,
    relative_path: str | None = None,
) -> None:
    """持久化用户上传文件（兼容 database 与 s3，先冻结 file_write_job，再写对象，再写元数据）。"""
    storage = file_storage or FileStorageService()
    file_id = str(metadata["id"])
    owner_id = str(actor["userId"])
    ref = storage.new_reference(file_id)
    created_iso = str(metadata["createdAt"])

    if ref.backend == "database":
        with engine.begin() as db:
            lock(db, "personal-files:" + owner_id)
            _stage_write_job(
                db,
                file_id=file_id,
                owner_id=owner_id,
                name=str(metadata["name"]),
                mime_type=str(metadata["mimeType"]),
                category="UPLOAD",
                digest=str(metadata["sha256"]),
                size_bytes=int(metadata["size"]),
                ref=ref,
                created_at_iso=created_iso,
                relative_path=relative_path,
            )
            storage.write(db, ref, content, str(metadata["mimeType"]), str(metadata["sha256"]))
            _insert_file_object(
                db,
                file_id=file_id,
                owner_id=owner_id,
                name=str(metadata["name"]),
                size_bytes=int(metadata["size"]),
                mime_type=str(metadata["mimeType"]),
                digest=str(metadata["sha256"]),
                category="UPLOAD",
                ref=ref,
                created_at_iso=created_iso,
            )
            _insert_personal_placement(
                db,
                file_id=file_id,
                owner_id=owner_id,
                display_name=str(metadata["name"]),
                folder_segments=folder,
                created_at_iso=created_iso,
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.file_write_job
                    SET job_status = 'SUCCEEDED', file_id = :id, state_updated_at_iso = :ts,
                        row_version = row_version + 1, updated_at = now()
                    WHERE id = :id
                    """
                ),
                {"id": file_id, "ts": _now_iso()},
            )
        return

    # S3 后端：先写 STAGED 任务，再在事务外写 S3 并回读验证，再短事务写元数据
    with engine.begin() as db:
        _stage_write_job(
            db,
            file_id=file_id,
            owner_id=owner_id,
            name=str(metadata["name"]),
            mime_type=str(metadata["mimeType"]),
            category="UPLOAD",
            digest=str(metadata["sha256"]),
            size_bytes=int(metadata["size"]),
            ref=ref,
            created_at_iso=created_iso,
            relative_path=relative_path,
        )
    try:
        storage.write(None, ref, content, str(metadata["mimeType"]), str(metadata["sha256"]))
        with engine.begin() as db:
            lock(db, "personal-files:" + owner_id)
            _insert_file_object(
                db,
                file_id=file_id,
                owner_id=owner_id,
                name=str(metadata["name"]),
                size_bytes=int(metadata["size"]),
                mime_type=str(metadata["mimeType"]),
                digest=str(metadata["sha256"]),
                category="UPLOAD",
                ref=ref,
                created_at_iso=created_iso,
            )
            _insert_personal_placement(
                db,
                file_id=file_id,
                owner_id=owner_id,
                display_name=str(metadata["name"]),
                folder_segments=folder,
                created_at_iso=created_iso,
            )
        _update_write_job_state(engine, file_id, "SUCCEEDED", linked_file_id=file_id)
    except Exception as exc:
        code = exc.code if isinstance(exc, SessionError) else "FILE_STORAGE_FAILED"
        try:
            _update_write_job_state(
                engine, file_id, "FAILED", error_code=code, error_message=f"文件持久化失败：{type(exc).__name__}"
            )
        except Exception:
            pass
        raise


def persist_migration_file(
    engine,
    actor: Mapping[str, Any],
    file_id: str,
    raw_name: str,
    mime_type: str,
    content: bytes,
    *,
    file_storage: FileStorageService | None = None,
) -> dict[str, Any]:
    """按预留 file_id 持久化迁移原件（对齐 FileService.persistMigration，不建个人目录入口）。"""
    if not _SAFE_ID_RE.match(file_id or ""):
        raise SessionError(400, "VALIDATION_FAILED", "文件或运行标识不合法")
    if not content:
        raise SessionError(400, "VALIDATION_FAILED", "文件内容不能为空")
    storage = file_storage or FileStorageService()
    digest = sha256(content).hexdigest()
    size = len(content)
    owner_id = str(actor["userId"])

    # 1. 短锁内检查或预留 file_write_job，冻结存储位置
    with engine.begin() as db:
        lock(db, "file-write-job:" + file_id)
        staged = db.execute(
            text("SELECT * FROM newplatform.file_write_job WHERE id = :id AND status_cd = 'VALID'"),
            {"id": file_id},
        ).mappings().first()
        if staged is not None:
            if str(staged["expected_sha256"]) != digest or int(staged["expected_size"]) != size:
                raise SessionError(409, "CONTENT_CONFLICT", "迁移文件ID已绑定其他内容")
            ref = reference_from_row(staged)
            name = str(staged["file_name"])
            resolved_mime = str(staged["mime_type"])
            created_iso = str(staged.get("file_created_at_iso") or _now_iso())
            owner_id = str(staged["owner_principal_id"])
        else:
            existing_file = db.execute(
                text("SELECT id FROM newplatform.file_object WHERE id = :id"),
                {"id": file_id},
            ).scalar()
            if existing_file is not None:
                raise SessionError(409, "DELETED_RECORD", "迁移文件记录已存在且缺少原始写入任务，不能隐式替换")
            clean = (raw_name or "file").replace("\\", "/").rsplit("/", 1)[-1]
            clean = re.sub(r"[\x00-\x1f\x7f]", "_", clean)[-240:]
            name = clean if clean.strip() else "file"
            resolved_mime = mime_type or "application/octet-stream"
            created_iso = _now_iso()
            ref = storage.new_reference(file_id)
            _stage_write_job(
                db,
                file_id=file_id,
                owner_id=owner_id,
                name=name,
                mime_type=resolved_mime,
                category="MIGRATION",
                digest=digest,
                size_bytes=size,
                ref=ref,
                created_at_iso=created_iso,
            )

    # 2. 对象写入（先校验对象是否已完整存在，缺失则执行条件创建/数据库写入）
    try:
        if ref.backend == "s3":
            present = False
            try:
                storage.s3.read_bytes(ref, size, digest)
                present = True
            except SessionError as missing:
                if missing.status != 404:
                    raise
            if not present:
                storage.write_migration(None, ref, content, resolved_mime, digest)
            with engine.begin() as db:
                lock(db, "personal-files:" + owner_id)
                exists = db.execute(text("SELECT id FROM newplatform.file_object WHERE id = :id"), {"id": file_id}).scalar()
                if exists is None:
                    _insert_file_object(
                        db,
                        file_id=file_id,
                        owner_id=owner_id,
                        name=name,
                        size_bytes=size,
                        mime_type=resolved_mime,
                        digest=digest,
                        category="MIGRATION",
                        ref=ref,
                        created_at_iso=created_iso,
                    )
        else:
            with engine.begin() as db:
                lock(db, "personal-files:" + owner_id)
                existing_blob = read_content(db, "file", ref.key)
                if existing_blob is None:
                    storage.write_migration(db, ref, content, resolved_mime, digest)
                exists = db.execute(text("SELECT id FROM newplatform.file_object WHERE id = :id"), {"id": file_id}).scalar()
                if exists is None:
                    _insert_file_object(
                        db,
                        file_id=file_id,
                        owner_id=owner_id,
                        name=name,
                        size_bytes=size,
                        mime_type=resolved_mime,
                        digest=digest,
                        category="MIGRATION",
                        ref=ref,
                        created_at_iso=created_iso,
                    )
        _update_write_job_state(engine, file_id, "SUCCEEDED", linked_file_id=file_id)
        return {"id": file_id, "name": name, "size": size, "mimeType": resolved_mime, "sha256": digest, "ownerId": owner_id}
    except Exception as exc:
        code = exc.code if isinstance(exc, SessionError) else "FILE_STORAGE_FAILED"
        try:
            _update_write_job_state(
                engine, file_id, "FAILED", error_code=code, error_message=f"迁移原件恢复失败：{type(exc).__name__}"
            )
        except Exception:
            pass
        raise
