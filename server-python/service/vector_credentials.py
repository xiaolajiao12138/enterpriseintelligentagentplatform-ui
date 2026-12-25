"""知识库多向量连接（Qdrant/Milvus/Weaviate/pgvector/Elasticsearch）与凭证隔离。

对齐 Java 源码：
- CredentialCipher.java（AES-256-GCM + UTF-8 AAD + v1:<base64(nonce12+ciphertext+tag16)>）
- KnowledgeVectorCredentials.java（专用命名空间与目标摘要绑定，通用凭证无法解密）
- KnowledgeVectorSettings.java（默认/自定义连接解析与防密钥转发）
- VectorStoreGateway.java & PostgresVectorStore.java（五种向量后端统一协议边界）
"""

from __future__ import annotations

import base64
from dataclasses import dataclass
from hashlib import sha256
import hmac
import json
import math
import os
import re
import secrets
from typing import Any, Callable, Mapping, Sequence
from urllib.parse import parse_qs, urlsplit
from uuid import UUID, uuid4

import httpx
from sqlalchemy import text

from repository.model_resources import directory_row
from service.directory_management import audit
from service.local_session import SessionError
from service.model_resources import require

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM as _CRYPTO_AESGCM
except ImportError:  # pragma: no cover - 当前运行环境无 cryptography 时走标准纯 Python AES-256-GCM
    _CRYPTO_AESGCM = None


VECTOR_TYPES = ("QDRANT", "MILVUS", "WEAVIATE", "PGVECTOR", "ELASTICSEARCH")
CONFIG_CREDENTIAL = "CONFIG:knowledge.vector"
CONFIG_DB_CREDENTIAL = "CONFIG:knowledge.vector:DB:"
WEAVIATE_DIMENSION_PREFIX = "newplatform-vector-dimensions:"
_COLLECTION_RE = re.compile(r"^newplatform_[a-z0-9_]{1,180}$")
_UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
_VECTOR_REF_RE = re.compile(
    r"^DB:knowledge\.vector\.[0-9a-f]{64}\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
)
_PG_PATH_RE = re.compile(r"^/[^/]+$")
_PG_SSLMODE_RE = re.compile(r"^sslmode=(disable|allow|prefer|require|verify-ca|verify-full)$")
_FORBIDDEN_SECRET_KEYS = ("vectorApiKey", "apiKey", "api_key", "secret", "token", "password")


# =============================================================================
# 标准 FIPS-197 AES-256 与 NIST SP 800-38D GCM（与 Java AES/GCM/NoPadding 互通）
# =============================================================================

_SBOX = (
    0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
    0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
    0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
    0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
    0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
    0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
    0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
    0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
    0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
    0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
    0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
    0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
    0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
    0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
    0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
    0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
)
_RCON = (0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)


def _xtime(a: int) -> int:
    return ((a << 1) ^ 0x1B) & 0xFF if (a & 0x80) else (a << 1)


def _aes256_expand_key(key: bytes) -> list[list[int]]:
    w: list[list[int]] = [list(key[i : i + 4]) for i in range(0, 32, 4)]
    for i in range(8, 60):
        temp = list(w[i - 1])
        if i % 8 == 0:
            temp = [_SBOX[temp[1]] ^ _RCON[i // 8], _SBOX[temp[2]], _SBOX[temp[3]], _SBOX[temp[0]]]
        elif i % 8 == 4:
            temp = [_SBOX[b] for b in temp]
        prev = w[i - 8]
        w.append([prev[j] ^ temp[j] for j in range(4)])
    return [
        [w[r * 4 + c][row] for c in range(4) for row in range(4)]
        for r in range(15)
    ]


def _aes256_encrypt_block(block: bytes, round_keys: list[list[int]]) -> bytes:
    s = [block[i] ^ round_keys[0][i] for i in range(16)]
    for r in range(1, 14):
        # SubBytes + ShiftRows（列主序：index = col * 4 + row）
        t = [
            _SBOX[s[0]], _SBOX[s[5]], _SBOX[s[10]], _SBOX[s[15]],
            _SBOX[s[4]], _SBOX[s[9]], _SBOX[s[14]], _SBOX[s[3]],
            _SBOX[s[8]], _SBOX[s[13]], _SBOX[s[2]], _SBOX[s[7]],
            _SBOX[s[12]], _SBOX[s[1]], _SBOX[s[6]], _SBOX[s[11]],
        ]
        rk = round_keys[r]
        # MixColumns + AddRoundKey
        out = [0] * 16
        for c in range(0, 16, 4):
            a0, a1, a2, a3 = t[c], t[c + 1], t[c + 2], t[c + 3]
            xor_all = a0 ^ a1 ^ a2 ^ a3
            out[c] = a0 ^ xor_all ^ _xtime(a0 ^ a1) ^ rk[c]
            out[c + 1] = a1 ^ xor_all ^ _xtime(a1 ^ a2) ^ rk[c + 1]
            out[c + 2] = a2 ^ xor_all ^ _xtime(a2 ^ a3) ^ rk[c + 2]
            out[c + 3] = a3 ^ xor_all ^ _xtime(a3 ^ a0) ^ rk[c + 3]
        s = out
    rk = round_keys[14]
    return bytes(
        [
            _SBOX[s[0]] ^ rk[0], _SBOX[s[5]] ^ rk[1], _SBOX[s[10]] ^ rk[2], _SBOX[s[15]] ^ rk[3],
            _SBOX[s[4]] ^ rk[4], _SBOX[s[9]] ^ rk[5], _SBOX[s[14]] ^ rk[6], _SBOX[s[3]] ^ rk[7],
            _SBOX[s[8]] ^ rk[8], _SBOX[s[13]] ^ rk[9], _SBOX[s[2]] ^ rk[10], _SBOX[s[7]] ^ rk[11],
            _SBOX[s[12]] ^ rk[12], _SBOX[s[1]] ^ rk[13], _SBOX[s[6]] ^ rk[14], _SBOX[s[11]] ^ rk[15],
        ]
    )


def _gf128_mul(x: int, y: int) -> int:
    z = 0
    v = y
    for i in range(127, -1, -1):
        if (x >> i) & 1:
            z ^= v
        lsb = v & 1
        v >>= 1
        if lsb:
            v ^= 0xE1000000000000000000000000000000
    return z


def _ghash(h_int: int, aad: bytes, ciphertext: bytes) -> bytes:
    y = 0
    for data in (aad, ciphertext):
        padded_len = ((len(data) + 15) // 16) * 16
        padded = data + b"\x00" * (padded_len - len(data))
        for offset in range(0, padded_len, 16):
            block_int = int.from_bytes(padded[offset : offset + 16], "big")
            y = _gf128_mul(y ^ block_int, h_int)
    lengths = ((len(aad) * 8) << 64) | (len(ciphertext) * 8)
    y = _gf128_mul(y ^ lengths, h_int)
    return y.to_bytes(16, "big")


def _gctr(round_keys: list[list[int]], icb: bytes, data: bytes) -> bytes:
    if not data:
        return b""
    prefix = icb[:12]
    counter = int.from_bytes(icb[12:], "big")
    out = bytearray()
    for offset in range(0, len(data), 16):
        cb = prefix + counter.to_bytes(4, "big")
        keystream = _aes256_encrypt_block(cb, round_keys)
        chunk = data[offset : offset + 16]
        out.extend(b ^ k for b, k in zip(chunk, keystream))
        counter = (counter + 1) & 0xFFFFFFFF
    return bytes(out)


def _pure_aes256_gcm_encrypt(key: bytes, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
    rks = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(b"\x00" * 16, rks), "big")
    j0 = nonce + b"\x00\x00\x00\x01"
    ctr1 = nonce + b"\x00\x00\x00\x02"
    ciphertext = _gctr(rks, ctr1, plaintext)
    s_bytes = _ghash(h_int, aad, ciphertext)
    tag = _gctr(rks, j0, s_bytes)
    return ciphertext + tag


def _pure_aes256_gcm_decrypt(key: bytes, nonce: bytes, ciphertext_and_tag: bytes, aad: bytes) -> bytes:
    if len(ciphertext_and_tag) < 16:
        raise ValueError("密文长度不足")
    ciphertext = ciphertext_and_tag[:-16]
    tag = ciphertext_and_tag[-16:]
    rks = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(b"\x00" * 16, rks), "big")
    j0 = nonce + b"\x00\x00\x00\x01"
    s_bytes = _ghash(h_int, aad, ciphertext)
    expected_tag = _gctr(rks, j0, s_bytes)
    if not hmac.compare_digest(expected_tag, tag):
        raise ValueError("GCM认证标签校验失败")
    ctr1 = nonce + b"\x00\x00\x00\x02"
    return _gctr(rks, ctr1, ciphertext)


class CredentialCipher:
    """AES-256-GCM 凭证加解密器，格式与 Java CredentialCipher 字节级兼容。"""

    def __init__(self, configured_key: str | None = None) -> None:
        self._configured_key = (
            os.getenv("NEWPLATFORM_CREDENTIALS_ENCRYPTION_KEY", "")
            if configured_key is None
            else configured_key
        )

    def _raw_key(self) -> bytes:
        if not self._configured_key or not self._configured_key.strip():
            raise SessionError(
                503,
                "SECRET_ENCRYPTION_NOT_CONFIGURED",
                "请在config/credentials.local.yml中配置platform.credentials.encryption-key（Base64编码的32字节主密钥）",
            )
        try:
            raw = base64.b64decode(self._configured_key.strip(), validate=True)
            if len(raw) != 32:
                raise ValueError("key length != 32")
            return raw
        except Exception:
            raise SessionError(
                503,
                "SECRET_ENCRYPTION_NOT_CONFIGURED",
                "凭证主密钥格式无效，须为Base64编码的32字节密钥",
            ) from None

    def encrypt(self, aad_name: str, value: str, *, nonce: bytes | None = None) -> str:
        key = self._raw_key()
        try:
            iv = secrets.token_bytes(12) if nonce is None else nonce
            if len(iv) != 12:
                raise ValueError("nonce must be 12 bytes")
            aad = aad_name.encode("utf-8")
            plain = value.encode("utf-8")
            if _CRYPTO_AESGCM is not None:
                encrypted = _CRYPTO_AESGCM(key).encrypt(iv, plain, aad)
            else:
                encrypted = _pure_aes256_gcm_encrypt(key, iv, plain, aad)
            return "v1:" + base64.b64encode(iv + encrypted).decode("ascii")
        except SessionError:
            raise
        except Exception:
            raise SessionError(500, "SECRET_ENCRYPTION_FAILED", "凭证加密失败") from None

    def decrypt(self, aad_name: str, value: str | None) -> str:
        key = self._raw_key()
        try:
            if not value or not value.startswith("v1:"):
                raise ValueError("missing v1 prefix")
            payload = base64.b64decode(value[3:], validate=True)
            if len(payload) < 28:
                raise ValueError("payload too short")
            iv = payload[:12]
            ct_tag = payload[12:]
            aad = aad_name.encode("utf-8")
            if _CRYPTO_AESGCM is not None:
                plain = _CRYPTO_AESGCM(key).decrypt(iv, ct_tag, aad)
            else:
                plain = _pure_aes256_gcm_decrypt(key, iv, ct_tag, aad)
            return plain.decode("utf-8")
        except SessionError:
            raise
        except Exception:
            raise SessionError(500, "SECRET_DECRYPTION_FAILED", "凭证解密失败，请核对配置文件中的主密钥") from None


# =============================================================================
# 向量连接端点校验、目标摘要与默认/自定义隔离
# =============================================================================


@dataclass(frozen=True)
class PostgresCredential:
    username: str
    password: str


def _invalid(message: str) -> SessionError:
    return SessionError(400, "VALIDATION_FAILED", message)


def _field(config: Mapping[str, Any], key: str, fallback: str = "") -> str:
    value = config.get(key)
    if value is None:
        return fallback
    if not isinstance(value, str):
        raise _invalid(f"{key} 必须为字符串")
    stripped = value.strip()
    return stripped if stripped else fallback


def _endpoint_parts(vector_type: str, url: str):
    endpoint = (url or "").strip()
    if vector_type == "PGVECTOR" and endpoint.lower().startswith("jdbc:"):
        endpoint = endpoint[5:]
    try:
        uri = urlsplit(endpoint)
        # 触发端口解析以便非法端口抛 ValueError
        _ = uri.port
    except ValueError:
        raise _invalid("向量服务地址格式不合法") from None
    return endpoint, uri


def validate_vector_endpoint(vector_type: str, url: str) -> None:
    """校验 HTTP 向量服务地址或 PGVECTOR 单库地址（仅允许单个合法 sslmode 参数）。"""
    if vector_type not in VECTOR_TYPES:
        raise _invalid("不支持的向量库类型")
    endpoint, uri = _endpoint_parts(vector_type, url)
    has_query_mark = "?" in endpoint
    has_hash_mark = "#" in endpoint
    if vector_type == "PGVECTOR":
        port = uri.port
        if (
            not uri.hostname
            or uri.username is not None
            or uri.password is not None
            or "@" in uri.netloc
            or has_hash_mark
            or uri.scheme.lower() != "postgresql"
            or (port is not None and (port == 0 or port > 65535))
            or not _PG_PATH_RE.match(uri.path or "")
            or (has_query_mark and not _PG_SSLMODE_RE.match(uri.query or ""))
        ):
            raise _invalid("PostgreSQL 地址须为 postgresql://主机:端口/数据库，可加 sslmode；请单独保存用户名和密码")
        return

    if (
        not uri.hostname
        or uri.username is not None
        or uri.password is not None
        or "@" in uri.netloc
        or has_query_mark
        or has_hash_mark
        or uri.scheme not in ("http", "https")
    ):
        raise _invalid("向量服务地址须为无内嵌凭证、查询参数或片段的 HTTP(S) 地址")


def endpoint_identity(vector_type: str, url: str) -> str:
    """计算规范化目标标识（主机小写、默认端口补齐、末尾斜杠剥离、PG保留sslmode），与 Java 完全一致。"""
    _, uri = _endpoint_parts(vector_type, url)
    is_pg = vector_type == "PGVECTOR"
    port = uri.port
    if port is None:
        port = 5432 if is_pg else (80 if uri.scheme.lower() == "http" else 443)
    raw_path = (uri.path or "").rstrip("/")
    base = f"{vector_type}\n{uri.scheme.lower()}\n{(uri.hostname or '').lower()}\n{port}\n{raw_path}"
    if is_pg and uri.query:
        return base + "\n" + uri.query
    return base


def target_digest(vector_type: str, url: str) -> str:
    """计算目标摘要（64位小写 SHA-256 十六进制）。"""
    return sha256(endpoint_identity(vector_type, url).encode("utf-8")).hexdigest()


def pg_jdbc_url(url: str) -> str:
    """将 postgresql:// 或 jdbc:postgresql:// 统一规范为 jdbc:postgresql://..."""
    _, uri = _endpoint_parts("PGVECTOR", url)
    query = f"?{uri.query}" if uri.query else ""
    return f"jdbc:postgresql://{uri.netloc}{uri.path}{query}"


def validate_postgres_credential(value: str) -> PostgresCredential:
    """校验 PGVECTOR 专用凭证 JSON：仅含 username（非空字符串）和 password（字符串，可空）。"""
    try:
        parsed = json.loads(value)
    except (TypeError, ValueError):
        raise _invalid("PostgreSQL 凭证必须包含用户名和密码") from None
    if (
        not isinstance(parsed, dict)
        or len(parsed) != 2
        or not isinstance(parsed.get("username"), str)
        or not parsed["username"].strip()
        or not isinstance(parsed.get("password"), str)
    ):
        raise _invalid("PostgreSQL 凭证必须包含用户名和密码")
    return PostgresCredential(username=parsed["username"].strip(), password=parsed["password"])


def validate_vector_reference(reference: str, vector_type: str, url: str) -> None:
    """校验自定义向量凭证引用：必须属于专用命名空间且目标摘要与当前类型+地址一致。"""
    if not _VECTOR_REF_RE.match(reference or ""):
        raise _invalid("自定义连接请使用本页保存的专用向量密钥")
    expected_prefix = f"DB:knowledge.vector.{target_digest(vector_type, url)}."
    if not reference.startswith(expected_prefix):
        raise SessionError(400, "VECTOR_CREDENTIAL_TARGET_MISMATCH", "向量库类型或地址已改变，请重新保存该连接的密钥")


def validate_vector_config(config: Mapping[str, Any]) -> None:
    """校验资源配置中的向量连接字段，完全对齐 KnowledgeVectorSettings.validate。"""
    mode = _field(config, "vectorMode", "DEFAULT")
    if mode not in ("DEFAULT", "CUSTOM"):
        raise _invalid("向量连接模式必须为 DEFAULT 或 CUSTOM")
    vector_type = _field(config, "vectorType", "QDRANT")
    if vector_type not in VECTOR_TYPES:
        raise _invalid("向量库类型必须为 QDRANT、MILVUS、WEAVIATE、PGVECTOR 或 ELASTICSEARCH")
    url = _field(config, "vectorUrl", "")
    if url:
        validate_vector_endpoint(vector_type, url)
    if mode == "CUSTOM" and not url:
        raise _invalid("自定义向量连接必须填写服务地址")
    reference = _field(config, "vectorCredentialRef", "")
    if reference:
        if not url:
            raise _invalid("保存自定义密钥前必须填写对应向量服务地址")
        validate_vector_reference(reference, vector_type, url)
    if mode == "CUSTOM" and vector_type == "PGVECTOR" and not reference:
        raise _invalid("PostgreSQL 连接请先保存数据库用户名和密码")
    for secret_key in _FORBIDDEN_SECRET_KEYS:
        val = config.get(secret_key)
        if val is not None and str(val).strip():
            raise _invalid("向量服务密钥不能直接保存在资源配置中")


def vector_type_of(config: Mapping[str, Any]) -> str:
    raw = str(config.get("vectorType") or "").strip()
    return raw if raw else "QDRANT"


def same_http_endpoint(left: str, right: str) -> bool:
    first, second = (left or "").strip(), (right or "").strip()
    try:
        a, b = urlsplit(first), urlsplit(second)
        if not a.scheme or not b.scheme or not a.hostname or not b.hostname:
            return first == second
        port_a = a.port if a.port is not None else (80 if a.scheme.lower() == "http" else 443 if a.scheme.lower() == "https" else -1)
        port_b = b.port if b.port is not None else (80 if b.scheme.lower() == "http" else 443 if b.scheme.lower() == "https" else -1)
        return (
            a.scheme.lower() == b.scheme.lower()
            and a.hostname.lower() == b.hostname.lower()
            and port_a == port_b
            and a.username == b.username
            and a.password == b.password
            and (a.path or "").rstrip("/") == (b.path or "").rstrip("/")
            and a.query == b.query
            and a.fragment == b.fragment
        )
    except ValueError:
        return first == second


def same_endpoint(vector_type: str, left: str, right: str) -> bool:
    if vector_type != "PGVECTOR":
        return same_http_endpoint(left, right)
    if not (left or "").strip() or not (right or "").strip():
        return (left or "").strip() == (right or "").strip()
    return endpoint_identity(vector_type, left) == endpoint_identity(vector_type, right)


def same_vector_store(left: Mapping[str, Any], right: Mapping[str, Any]) -> bool:
    """比较两端索引是否指向同一向量后端（类型+规范化地址），凭证轮换不触发重建。"""
    lt, rt = vector_type_of(left), vector_type_of(right)
    return lt == rt and same_endpoint(lt, str(left.get("qdrantUrl") or ""), str(right.get("qdrantUrl") or ""))


def vector_snapshot(config: Mapping[str, Any]) -> dict[str, str]:
    """生成写入索引代次的冻结连接快照（绝不保存文件密钥原文）。"""
    return {
        "vectorType": vector_type_of(config),
        "qdrantUrl": str(config.get("qdrantUrl") or ""),
        "qdrantCredentialRef": str(config.get("qdrantCredentialRef") or ""),
    }


@dataclass(frozen=True)
class KnowledgeVectorSettings:
    """平台默认向量连接配置与运行时凭证解析。"""

    default_type: str = "QDRANT"
    default_url: str = ""
    default_api_key: str = ""
    default_credential_ref: str = ""
    default_username: str = ""
    default_password: str = ""

    def __post_init__(self) -> None:
        object.__setattr__(self, "default_type", (self.default_type or "QDRANT").strip().upper())
        object.__setattr__(self, "default_url", (self.default_url or "").strip().rstrip("/"))
        object.__setattr__(self, "default_api_key", self.default_api_key or "")
        object.__setattr__(self, "default_credential_ref", (self.default_credential_ref or "").strip())
        object.__setattr__(self, "default_username", (self.default_username or "").strip())
        object.__setattr__(self, "default_password", self.default_password or "")

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> "KnowledgeVectorSettings":
        src = os.environ if env is None else env
        url = src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_URL") or src.get("NEWPLATFORM_QDRANT_URL") or ""
        cred_ref = src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_CREDENTIAL_REF") or src.get("NEWPLATFORM_MEMORY_QDRANT_CREDENTIAL_REF") or ""
        return cls(
            default_type=src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_TYPE", "QDRANT"),
            default_url=url,
            default_api_key=src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_API_KEY", ""),
            default_credential_ref=cred_ref,
            default_username=src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_USERNAME", ""),
            default_password=src.get("NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD", ""),
        )

    def has_default_credential(self) -> bool:
        return bool(self.default_username) if self.default_type == "PGVECTOR" else bool(self.default_api_key.strip())

    def resolve(self, config: Mapping[str, Any]) -> dict[str, Any]:
        """将资源配置解析为运行态配置（含 vectorType / qdrantUrl / qdrantCredentialRef）。"""
        resolved = dict(config)
        if _field(config, "vectorMode", "DEFAULT") == "CUSTOM":
            resolved["vectorType"] = _field(config, "vectorType", "QDRANT")
            resolved["qdrantUrl"] = _field(config, "vectorUrl", "").rstrip("/")
            resolved["qdrantCredentialRef"] = _field(config, "vectorCredentialRef", "")
            return resolved

        if self.default_type not in VECTOR_TYPES:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "平台默认向量库类型未正确配置")
        if self.default_url:
            validate_vector_endpoint(self.default_type, self.default_url)
        if self.default_type == "PGVECTOR" and not self.default_username and not self.default_credential_ref:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "平台默认 PostgreSQL 连接未配置用户名或凭证引用")

        resolved["vectorType"] = self.default_type
        resolved["qdrantUrl"] = self.default_url
        if self.has_default_credential():
            resolved["qdrantCredentialRef"] = CONFIG_CREDENTIAL
        elif self.default_credential_ref:
            resolved["qdrantCredentialRef"] = f"CONFIG:knowledge.vector:{self.default_credential_ref}"
        else:
            resolved["qdrantCredentialRef"] = ""
        return resolved

    def resolve_credential(
        self,
        frozen_config: Mapping[str, Any],
        *,
        custom_resolver: Callable[[Mapping[str, Any]], str],
        secret_resolver: Callable[[str], str] | None = None,
    ) -> str:
        """按冻结快照解析真实密钥；禁止跨目标转发或新代以裸全局 DB 引用绕过专用入口。"""
        reference = str(frozen_config.get("qdrantCredentialRef") or "").strip()
        if reference.startswith("DB:knowledge.vector."):
            return custom_resolver(frozen_config)
        if reference.startswith(CONFIG_DB_CREDENTIAL):
            if secret_resolver is None:
                raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "平台凭证解析器未配置")
            return secret_resolver(reference[len("CONFIG:knowledge.vector:") :])
        if reference != CONFIG_CREDENTIAL:
            if not reference:
                return ""
            if "vectorType" not in frozen_config:
                if secret_resolver is None:
                    raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "平台凭证解析器未配置")
                return secret_resolver(reference)
            raise _invalid("新向量连接不能使用任意平台凭证引用，请重新保存连接密钥")

        if (
            self.default_type != vector_type_of(frozen_config)
            or not same_endpoint(self.default_type, self.default_url, str(frozen_config.get("qdrantUrl") or ""))
            or not self.has_default_credential()
        ):
            raise SessionError(
                409,
                "VECTOR_CREDENTIAL_CHANGED",
                "该索引使用的默认连接密钥已变更，请恢复原连接配置后清理旧索引",
            )
        if self.default_type == "PGVECTOR":
            return json.dumps({"username": self.default_username, "password": self.default_password}, ensure_ascii=False)
        return self.default_api_key


# =============================================================================
# 凭证数据库存取与专用保存入口
# =============================================================================


class DatabaseCredentialStore:
    """持久化密文到 PostgreSQL newplatform.platform_credential 表。"""

    def save(self, engine, name: str, encrypted_value: str) -> None:
        with engine.begin() as db:
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.platform_credential (name, encrypted_value, row_version, created_at, updated_at)
                    VALUES (:name, :encrypted_value, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    ON CONFLICT (name) DO UPDATE SET
                        encrypted_value = EXCLUDED.encrypted_value,
                        row_version = newplatform.platform_credential.row_version + 1,
                        updated_at = CURRENT_TIMESTAMP
                    """
                ),
                {"name": name, "encrypted_value": encrypted_value},
            )

    def find(self, engine, name: str) -> str | None:
        with engine.connect() as db:
            return db.execute(
                text("SELECT encrypted_value FROM newplatform.platform_credential WHERE name = :name"),
                {"name": name},
            ).scalar()


def _require_capability(actor: Mapping[str, Any], capability: str) -> None:
    if actor.get("platformAdmin"):
        return
    if capability not in (actor.get("capabilities") or ()):
        raise SessionError(403, "PERMISSION_DENIED", "缺少所需平台能力：" + capability)


def save_vector_credential(
    engine,
    actor: Mapping[str, Any],
    body: Mapping[str, Any],
    *,
    cipher: CredentialCipher | None = None,
    store: Any = None,
) -> dict[str, str]:
    """保存知识库自定义向量连接专用密钥，返回加密引用 DB:knowledge.vector.<digest>.<uuid>。"""
    action = "KNOWLEDGE_VECTOR_CREDENTIAL_CREATE"
    try:
        if not isinstance(body, Mapping):
            raise _invalid("请求字段或格式不合法")
        if str(actor.get("userId") or "").startswith("api-key:") or bool(actor.get("apiKeyId")):
            raise SessionError(403, "PERMISSION_DENIED", "API Key不能保存知识库连接密钥")

        raw_resource_id = body.get("resourceId")
        if raw_resource_id is not None and not isinstance(raw_resource_id, str):
            raise _invalid("resourceId 必须为字符串")
        resource_id = (raw_resource_id or "").strip()

        if not resource_id:
            _require_capability(actor, "RESOURCE_CREATE")
        else:
            with engine.connect() as db:
                row = directory_row(db, resource_id)
                require(db, row, actor, resource_id, "EDIT")
                if row["resource_type"] != "KNOWLEDGE":
                    raise _invalid("连接密钥只能用于知识库资源")

        value = body.get("value")
        if not isinstance(value, str) or not value.strip() or len(value) > 16384:
            raise _invalid("密钥不能为空且长度不能超过16384个字符")

        raw_type = body.get("vectorType")
        if raw_type is not None and not isinstance(raw_type, str):
            raise _invalid("vectorType 必须为字符串")
        vector_type = (raw_type or "").strip() or "QDRANT"

        raw_url = body.get("vectorUrl")
        if raw_url is not None and not isinstance(raw_url, str):
            raise _invalid("vectorUrl 必须为字符串")
        vector_url = (raw_url or "").strip()

        validate_vector_endpoint(vector_type, vector_url)
        if vector_type == "PGVECTOR":
            validate_postgres_credential(value)

        cred_uuid = str(uuid4())
        name = f"knowledge.vector.{target_digest(vector_type, vector_url)}.{cred_uuid}"
        active_cipher = cipher or CredentialCipher()
        # 专用 AAD 前缀 KNOWLEDGE_VECTOR: 使通用凭证解密器即使知道 DB: 名称也无法解密
        encrypted = active_cipher.encrypt("KNOWLEDGE_VECTOR:" + name, value)
        active_store = store or DatabaseCredentialStore()
        active_store.save(engine, name, encrypted)
        reference = "DB:" + name
    except SessionError as exc:
        audit(engine, actor, action, ("KNOWLEDGE_VECTOR_CREDENTIAL", None, None), exc)
        raise

    audit(engine, actor, action, ("KNOWLEDGE_VECTOR_CREDENTIAL", cred_uuid, None), None)
    return {"credentialRef": reference}


def resolve_custom_vector_credential(
    engine,
    frozen_config: Mapping[str, Any],
    *,
    cipher: CredentialCipher | None = None,
    store: Any = None,
) -> str:
    """运行时按冻结快照绑定的类型和地址复核并解密自定义向量密钥。"""
    reference = str(frozen_config.get("qdrantCredentialRef") or "").strip()
    validate_vector_reference(reference, vector_type_of(frozen_config), str(frozen_config.get("qdrantUrl") or ""))
    name = reference[3:]
    active_store = store or DatabaseCredentialStore()
    encrypted = active_store.find(engine, name)
    if encrypted is None:
        raise SessionError(424, "DEPENDENCY_NOT_CONFIGURED", "自定义向量连接密钥未配置")
    active_cipher = cipher or CredentialCipher()
    return active_cipher.decrypt("KNOWLEDGE_VECTOR:" + name, encrypted)


def resolve_vector_credential(
    engine,
    frozen_config: Mapping[str, Any],
    *,
    settings: KnowledgeVectorSettings | None = None,
    cipher: CredentialCipher | None = None,
    store: Any = None,
    secret_resolver: Callable[[str], str] | None = None,
) -> str:
    """统一凭证解析入口（默认直接配置 / 默认 DB 引用 / 自定义专用引用 / 旧无类型快照）。"""
    active_settings = settings or KnowledgeVectorSettings.from_env()
    return active_settings.resolve_credential(
        frozen_config,
        custom_resolver=lambda cfg: resolve_custom_vector_credential(engine, cfg, cipher=cipher, store=store),
        secret_resolver=secret_resolver,
    )


# =============================================================================
# 五种向量数据库统一协议网关（Qdrant / Milvus / Weaviate / pgvector / ES）
# =============================================================================


def _response_error() -> SessionError:
    return SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "向量服务返回失败或不合法的协议数据")


def _incompatible_error() -> SessionError:
    return SessionError(409, "VECTOR_SCHEMA_MISMATCH", "已有向量集合结构与当前索引不一致")


def _check_dimension(existing: int, expected: int) -> None:
    if existing != expected:
        raise SessionError(409, "VECTOR_DIMENSION_MISMATCH", "已有向量集合维度与当前模型不一致")


def _as_dict(value: Any) -> Mapping[str, Any]:
    if isinstance(value, Mapping):
        return value
    raise _response_error()


def _as_list(value: Any) -> list[Any]:
    if isinstance(value, list):
        return value
    raise _response_error()


def _nonempty(value: Any) -> bool:
    if value is None:
        return False
    if isinstance(value, (list, tuple, set, dict)):
        return len(value) > 0
    return True


def _as_int(value: Any) -> int:
    if isinstance(value, bool):
        raise _response_error()
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        if not math.isfinite(value) or int(value) != value:
            raise _response_error()
        return int(value)
    if isinstance(value, str) and value.isdigit():
        return int(value)
    raise _response_error()


def _validate_vector(value: Any) -> list[float]:
    if not isinstance(value, list) or not value:
        raise _invalid("向量必须为非空有限数字数组")
    out: list[float] = []
    for item in value:
        if isinstance(item, bool) or not isinstance(item, (int, float)) or not math.isfinite(float(item)):
            raise _invalid("向量必须为非空有限数字数组")
        out.append(float(item))
    return out


def _positive_int(value: Any) -> int:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise _invalid("向量文档及版本字段不合法")
    num = float(value)
    if not math.isfinite(num) or int(num) != num or int(num) <= 0:
        raise _invalid("向量文档及版本字段不合法")
    return int(num)


def _weaviate_class(collection: str) -> str:
    return "N" + collection[1:]


def pgvector_table_name(collection: str) -> str:
    """确定性表名：newplatform_v_ + SHA-256 前 48 位，总长 62 字节不触发 PostgreSQL 63 字节截断。"""
    return "newplatform_v_" + sha256(collection.encode("utf-8")).hexdigest()[:48]


def _quote_ident(ident: str) -> str:
    return '"' + ident.replace('"', '""') + '"'


def _vector_literal(vector: Sequence[float]) -> str:
    return "[" + ",".join(str(float(v)) for v in vector) + "]"


class PostgresVectorStore:
    """PostgreSQL pgvector 独立目标表适配器（不自动安装 vector 扩展，支持非 public 扩展 schema）。"""

    def __init__(
        self,
        url: str,
        credential: PostgresCredential,
        *,
        connect_fn: Callable[[str, PostgresCredential], Any] | None = None,
    ) -> None:
        self.url = url
        self.credential = credential
        self._connect_fn = connect_fn

    def _open(self):
        if self._connect_fn is not None:
            return self._connect_fn(self.url, self.credential)
        import psycopg

        _, uri = _endpoint_parts("PGVECTOR", self.url)
        kwargs: dict[str, Any] = {
            "host": uri.hostname,
            "port": uri.port or 5432,
            "dbname": uri.path.lstrip("/"),
            "user": self.credential.username,
            "password": self.credential.password,
            "connect_timeout": 10,
        }
        qs = parse_qs(uri.query)
        if "sslmode" in qs:
            kwargs["sslmode"] = qs["sslmode"][0]
        return psycopg.connect(**kwargs)

    @staticmethod
    def _table(collection: str) -> str:
        return '"public".' + _quote_ident(pgvector_table_name(collection))

    @staticmethod
    def _extension_schema(cur) -> str:
        cur.execute(
            "SELECT n.nspname FROM pg_catalog.pg_extension e "
            "JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace WHERE e.extname = 'vector'"
        )
        row = cur.fetchone()
        if not row:
            raise SessionError(
                503,
                "PGVECTOR_EXTENSION_REQUIRED",
                "目标PostgreSQL尚未安装pgvector扩展，请由管理员准备后重试",
            )
        return str(row[0])

    @staticmethod
    def _verify_schema(cur, collection: str, vector_schema: str, dimensions: int) -> None:
        tname = pgvector_table_name(collection)
        cur.execute(
            "SELECT a.attname, t.typname, tn.nspname, a.atttypmod, a.attnotnull "
            "FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid "
            "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
            "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
            "WHERE n.nspname = 'public' AND c.relname = %s AND a.attnum > 0 AND NOT a.attisdropped",
            (tname,),
        )
        columns = {str(r[0]): (str(r[1]), str(r[2]), int(r[3]), bool(r[4])) for r in cur.fetchall()}
        if (
            len(columns) != 4
            or columns.get("id") != ("uuid", "pg_catalog", -1, True)
            or columns.get("document_id") != ("varchar", "pg_catalog", 132, True)
            or columns.get("source_version") != ("int8", "pg_catalog", -1, True)
        ):
            raise _incompatible_error()
        vec = columns.get("vector")
        if vec is None or vec[0] != "vector" or vec[1] != vector_schema or not vec[3]:
            raise _incompatible_error()
        _check_dimension(vec[2], dimensions)
        cur.execute(
            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_index i "
            "JOIN pg_catalog.pg_class c ON c.oid = i.indrelid JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attname = 'id' "
            "WHERE n.nspname = 'public' AND c.relname = %s AND i.indisprimary AND i.indnatts = 1 AND i.indkey[0] = a.attnum)",
            (tname,),
        )
        pk_row = cur.fetchone()
        if not pk_row or not bool(pk_row[0]):
            raise _incompatible_error()

    def create(self, collection: str, dimensions: int) -> None:
        conn = None
        try:
            conn = self._open()
            with conn.cursor() as cur:
                vector_schema = self._extension_schema(cur)
                cur.execute(
                    "SELECT c.relkind FROM pg_catalog.pg_class c "
                    "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    "WHERE n.nspname = 'public' AND c.relname = %s",
                    (pgvector_table_name(collection),),
                )
                row = cur.fetchone()
                if row is not None:
                    if str(row[0]) != "r":
                        raise _incompatible_error()
                    self._verify_schema(cur, collection, vector_schema, dimensions)
                else:
                    cur.execute(
                        f"CREATE TABLE {self._table(collection)} ("
                        "id pg_catalog.uuid PRIMARY KEY, "
                        "document_id pg_catalog.varchar(128) NOT NULL, "
                        "source_version pg_catalog.int8 NOT NULL, "
                        f'vector {_quote_ident(vector_schema)}."vector"({dimensions}) NOT NULL)'
                    )
            conn.commit()
        except SessionError:
            if conn is not None:
                conn.rollback()
            raise
        except Exception:
            if conn is not None:
                conn.rollback()
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败") from None
        finally:
            if conn is not None:
                conn.close()

    def upsert(self, collection: str, rows: Sequence[Mapping[str, Any]]) -> None:
        conn = None
        try:
            conn = self._open()
            with conn.cursor() as cur:
                vector_type = f'{_quote_ident(self._extension_schema(cur))}."vector"'
                sql = (
                    f"INSERT INTO {self._table(collection)} (id, document_id, source_version, vector) "
                    f"VALUES (%s, %s, %s, CAST(%s AS {vector_type})) "
                    "ON CONFLICT (id) DO UPDATE SET "
                    "document_id = EXCLUDED.document_id, source_version = EXCLUDED.source_version, vector = EXCLUDED.vector"
                )
                for row in rows:
                    cur.execute(
                        sql,
                        (
                            str(UUID(str(row["id"]))),
                            str(row["documentId"]),
                            int(row["sourceVersion"]),
                            _vector_literal(row["vector"]),
                        ),
                    )
                    if cur.rowcount not in (1, -1):
                        raise _response_error()
            conn.commit()
        except SessionError:
            if conn is not None:
                conn.rollback()
            raise
        except Exception:
            if conn is not None:
                conn.rollback()
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败") from None
        finally:
            if conn is not None:
                conn.close()

    def count(self, collection: str, document_id: str, version: int) -> int:
        conn = None
        try:
            conn = self._open()
            with conn.cursor() as cur:
                cur.execute(
                    f"SELECT count(*) AS point_count FROM {self._table(collection)} "
                    "WHERE document_id = %s AND source_version = %s",
                    (document_id, version),
                )
                row = cur.fetchone()
                if not row or row[0] is None or int(row[0]) < 0:
                    raise _response_error()
                return int(row[0])
        except SessionError:
            raise
        except Exception as exc:
            if getattr(exc, "sqlstate", None) == "42P01":
                return 0
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败") from None
        finally:
            if conn is not None:
                conn.close()

    def search(
        self,
        collection: str,
        vector: Sequence[float],
        document_id: str,
        version: int,
        top_k: int,
    ) -> list[dict[str, Any]]:
        conn = None
        try:
            conn = self._open()
            with conn.cursor() as cur:
                schema = _quote_ident(self._extension_schema(cur))
                cur.execute(
                    f'SELECT id, 1 - (vector OPERATOR({schema}.<=>) CAST(%s AS {schema}."vector")) AS score '
                    f"FROM {self._table(collection)} "
                    "WHERE document_id = %s AND source_version = %s "
                    "ORDER BY score DESC, id LIMIT %s",
                    (_vector_literal(vector), document_id, version, top_k),
                )
                hits: list[dict[str, Any]] = []
                for row in cur.fetchall():
                    if row[0] is None or row[1] is None or not math.isfinite(float(row[1])):
                        raise _response_error()
                    hits.append({"id": str(row[0]), "score": float(row[1])})
                return hits
        except SessionError:
            raise
        except Exception:
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败") from None
        finally:
            if conn is not None:
                conn.close()

    def delete(self, collection: str) -> None:
        conn = None
        try:
            conn = self._open()
            with conn.cursor() as cur:
                cur.execute(f"DROP TABLE IF EXISTS {self._table(collection)}")
            conn.commit()
        except Exception:
            if conn is not None:
                conn.rollback()
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败") from None
        finally:
            if conn is not None:
                conn.close()


class VectorStoreGateway:
    """五种向量数据库协议网关；只操作 newplatform_* 集合，返回 ID/分数不透传正文。"""

    def __init__(
        self,
        *,
        engine=None,
        settings: KnowledgeVectorSettings | None = None,
        cipher: CredentialCipher | None = None,
        credential_store: Any = None,
        secret_resolver: Callable[[str], str] | None = None,
        http_client: httpx.Client | None = None,
        pg_connect_fn: Callable[[str, PostgresCredential], Any] | None = None,
    ) -> None:
        self._engine = engine
        self._settings = settings or KnowledgeVectorSettings.from_env()
        self._cipher = cipher
        self._credential_store = credential_store
        self._secret_resolver = secret_resolver
        self._external_http = http_client
        self._pg_connect_fn = pg_connect_fn

    def _connection(self, config: Mapping[str, Any], collection: str) -> tuple[str, str, str, PostgresCredential | None]:
        if not collection or not _COLLECTION_RE.match(collection):
            raise _invalid("禁止访问非本平台向量集合")
        vtype = vector_type_of(config)
        if vtype not in VECTOR_TYPES:
            raise _invalid("不支持的向量库类型")
        url = str(config.get("qdrantUrl") or "").strip().rstrip("/")
        if not url:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "知识库未配置向量服务地址")
        validate_vector_endpoint(vtype, url)
        credential = resolve_vector_credential(
            self._engine,
            config,
            settings=self._settings,
            cipher=self._cipher,
            store=self._credential_store,
            secret_resolver=self._secret_resolver,
        )
        if vtype == "PGVECTOR":
            return vtype, pg_jdbc_url(url), "", validate_postgres_credential(credential)
        return vtype, url, credential, None

    def _postgres(self, url: str, cred: PostgresCredential) -> PostgresVectorStore:
        return PostgresVectorStore(url, cred, connect_fn=self._pg_connect_fn)

    def _call_http(
        self,
        vtype: str,
        base_url: str,
        credential: str,
        method: str,
        path: str,
        body: Any = None,
        *,
        missing_allowed: bool = False,
    ) -> Any:
        headers: dict[str, str] = {}
        if credential and credential.strip():
            if vtype == "QDRANT":
                headers["api-key"] = credential
            elif vtype == "ELASTICSEARCH":
                headers["Authorization"] = f"ApiKey {credential}"
            else:
                headers["Authorization"] = f"Bearer {credential}"

        owns = self._external_http is None
        client = self._external_http or httpx.Client(follow_redirects=False, timeout=60.0, trust_env=False)
        try:
            if isinstance(body, str):
                headers["Content-Type"] = "application/x-ndjson"
                resp = client.request(method, base_url + path, headers=headers, content=body.encode("utf-8"))
            elif body is not None:
                resp = client.request(method, base_url + path, headers=headers, json=body)
            else:
                resp = client.request(method, base_url + path, headers=headers)

            if missing_allowed and resp.status_code == 404:
                return None
            if not (200 <= resp.status_code < 300):
                raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", f"{vtype} HTTP {resp.status_code}")
            if not resp.content:
                return {}
            return resp.json()
        except SessionError:
            raise
        except Exception:
            raise SessionError(502, "DOWNSTREAM_UNAVAILABLE", f"{vtype} 向量服务调用失败") from None
        finally:
            if owns:
                client.close()

    @staticmethod
    def _qdrant(value: Any) -> Mapping[str, Any]:
        obj = _as_dict(value)
        if obj.get("status") != "ok":
            raise _response_error()
        return obj

    @staticmethod
    def _milvus(value: Any) -> Any:
        obj = _as_dict(value)
        if _as_int(obj.get("code")) != 0 or "data" not in obj:
            raise _response_error()
        return obj["data"]

    @staticmethod
    def _weaviate(value: Any) -> Mapping[str, Any]:
        obj = _as_dict(value)
        if _nonempty(obj.get("error")) or _nonempty(obj.get("errors")):
            raise _response_error()
        return obj

    @staticmethod
    def _es(value: Any) -> Mapping[str, Any]:
        obj = _as_dict(value)
        if _nonempty(obj.get("error")):
            raise _response_error()
        return obj

    def _milvus_exists(self, base_url: str, cred: str, collection: str) -> bool:
        data = _as_dict(
            self._milvus(
                self._call_http("MILVUS", base_url, cred, "POST", "/v2/vectordb/collections/has", {"collectionName": collection})
            )
        )
        if not isinstance(data.get("has"), bool):
            raise _response_error()
        return data["has"]

    def create(self, config: Mapping[str, Any], collection: str, dimensions: int) -> None:
        """创建或校验本平台独立向量集合，维度或 schema 不兼容立即拒绝。"""
        vtype, url, cred, pg_cred = self._connection(config, collection)
        if isinstance(dimensions, bool) or not isinstance(dimensions, int) or dimensions <= 0:
            raise _invalid("向量维度必须为正整数")

        if vtype == "PGVECTOR":
            assert pg_cred is not None
            self._postgres(url, pg_cred).create(collection, dimensions)
            return

        if vtype == "ELASTICSEARCH":
            existing = self._call_http(vtype, url, cred, "GET", f"/{collection}/_mapping", missing_allowed=True)
            if existing is not None:
                props = _as_dict(_as_dict(_as_dict(self._es(existing).get(collection)).get("mappings")).get("properties"))
                vec = _as_dict(props.get("vector"))
                _check_dimension(_as_int(vec.get("dims")), dimensions)
                if (
                    vec.get("type") != "dense_vector"
                    or vec.get("index") is not True
                    or vec.get("similarity") != "cosine"
                    or _as_dict(props.get("documentId")).get("type") != "keyword"
                    or _as_dict(props.get("sourceVersion")).get("type") != "long"
                ):
                    raise _incompatible_error()
            else:
                res = self._es(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "PUT",
                        f"/{collection}",
                        {
                            "mappings": {
                                "properties": {
                                    "vector": {
                                        "type": "dense_vector",
                                        "dims": dimensions,
                                        "index": True,
                                        "similarity": "cosine",
                                    },
                                    "documentId": {"type": "keyword"},
                                    "sourceVersion": {"type": "long"},
                                }
                            }
                        },
                    )
                )
                if res.get("acknowledged") is not True or res.get("shards_acknowledged") is not True or res.get("index") != collection:
                    raise _response_error()
            return

        if vtype == "QDRANT":
            existing = self._call_http(vtype, url, cred, "GET", f"/collections/{collection}", missing_allowed=True)
            if existing is not None:
                vectors = _as_dict(
                    _as_dict(_as_dict(_as_dict(self._qdrant(existing).get("result")).get("config")).get("params")).get("vectors")
                )
                _check_dimension(_as_int(vectors.get("size")), dimensions)
                if vectors.get("distance") != "Cosine":
                    raise _incompatible_error()
            else:
                created = self._qdrant(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "PUT",
                        f"/collections/{collection}",
                        {"vectors": {"size": dimensions, "distance": "Cosine"}},
                    )
                )
                if created.get("result") is not True:
                    raise _response_error()
            return

        if vtype == "MILVUS":
            if self._milvus_exists(url, cred, collection):
                desc = _as_dict(
                    self._milvus(
                        self._call_http(vtype, url, cred, "POST", "/v2/vectordb/collections/describe", {"collectionName": collection})
                    )
                )
                fields = _as_list(desc.get("fields"))
                vec_field = next((_as_dict(f) for f in fields if _as_dict(f).get("name") == "vector"), None)
                if vec_field is None:
                    raise _response_error()
                params = _as_list(vec_field.get("params"))
                dim_param = next((_as_dict(p) for p in params if _as_dict(p).get("key") == "dim"), None)
                if dim_param is None:
                    raise _response_error()
                _check_dimension(_as_int(dim_param.get("value")), dimensions)
                if vec_field.get("type") != "FloatVector":
                    raise _incompatible_error()
            else:
                schema = {
                    "autoID": False,
                    "enableDynamicField": False,
                    "fields": [
                        {"fieldName": "id", "dataType": "VarChar", "isPrimary": True, "elementTypeParams": {"max_length": 36}},
                        {"fieldName": "documentId", "dataType": "VarChar", "elementTypeParams": {"max_length": 128}},
                        {"fieldName": "sourceVersion", "dataType": "Int64"},
                        {"fieldName": "vector", "dataType": "FloatVector", "elementTypeParams": {"dim": dimensions}},
                    ],
                }
                self._milvus(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "POST",
                        "/v2/vectordb/collections/create",
                        {
                            "collectionName": collection,
                            "consistencyLevel": "Strong",
                            "schema": schema,
                            "indexParams": [
                                {
                                    "fieldName": "vector",
                                    "indexName": "vector_index",
                                    "metricType": "COSINE",
                                    "params": {"index_type": "AUTOINDEX"},
                                }
                            ],
                        },
                    )
                )
            self._milvus(self._call_http(vtype, url, cred, "POST", "/v2/vectordb/collections/load", {"collectionName": collection}))
            return

        if vtype == "WEAVIATE":
            cname = _weaviate_class(collection)
            existing = self._call_http(vtype, url, cred, "GET", f"/v1/schema/{cname}", missing_allowed=True)
            if existing is not None:
                schema = self._weaviate(existing)
                if schema.get("class") != cname:
                    raise _response_error()
                desc = str(schema.get("description") or "")
                if not desc.startswith(WEAVIATE_DIMENSION_PREFIX):
                    raise _incompatible_error()
                _check_dimension(_as_int(desc[len(WEAVIATE_DIMENSION_PREFIX) :]), dimensions)
                if schema.get("vectorizer") != "none" or _as_dict(schema.get("vectorIndexConfig")).get("distance") != "cosine":
                    raise _incompatible_error()
            else:
                self._weaviate(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "POST",
                        "/v1/schema",
                        {
                            "class": cname,
                            "description": WEAVIATE_DIMENSION_PREFIX + str(dimensions),
                            "vectorizer": "none",
                            "vectorIndexType": "hnsw",
                            "vectorIndexConfig": {"distance": "cosine"},
                            "properties": [
                                {"name": "documentId", "dataType": ["text"], "tokenization": "field"},
                                {"name": "sourceVersion", "dataType": ["int"]},
                            ],
                        },
                    )
                )

    def upsert(self, config: Mapping[str, Any], collection: str, points: Sequence[Mapping[str, Any]]) -> None:
        """批量写入向量并核验每一条写入结果完整成功。"""
        vtype, url, cred, pg_cred = self._connection(config, collection)
        if not points:
            raise _invalid("向量批次不能为空")

        rows: list[dict[str, Any]] = []
        ids: set[str] = set()
        expected_dim = -1
        for point in points:
            pid = point.get("id")
            if not isinstance(pid, str) or not _UUID_RE.match(pid) or pid in ids:
                raise _invalid("向量点ID必须为互不重复的UUID")
            ids.add(pid)
            vec = _validate_vector(point.get("vector"))
            if expected_dim != -1 and expected_dim != len(vec):
                raise _invalid("同批向量维度必须一致")
            expected_dim = len(vec)
            payload = point.get("payload") if isinstance(point.get("payload"), Mapping) else {}
            doc_id = payload.get("documentId")
            if not isinstance(doc_id, str) or not doc_id.strip() or len(doc_id) > 128:
                raise _invalid("向量文档及版本字段不合法")
            version = _positive_int(payload.get("sourceVersion"))
            if vtype == "WEAVIATE":
                rows.append(
                    {
                        "class": _weaviate_class(collection),
                        "id": pid,
                        "vector": vec,
                        "properties": {"documentId": doc_id, "sourceVersion": version},
                    }
                )
            else:
                rows.append({"id": pid, "vector": vec, "documentId": doc_id, "sourceVersion": version})

        if vtype == "PGVECTOR":
            assert pg_cred is not None
            self._postgres(url, pg_cred).upsert(collection, rows)
            return

        if vtype == "ELASTICSEARCH":
            lines: list[str] = []
            for row in rows:
                lines.append(json.dumps({"index": {"_id": row["id"]}}, separators=(",", ":")))
                lines.append(
                    json.dumps(
                        {"vector": row["vector"], "documentId": row["documentId"], "sourceVersion": row["sourceVersion"]},
                        separators=(",", ":"),
                    )
                )
            ndjson = "\n".join(lines) + "\n"
            res = self._es(self._call_http(vtype, url, cred, "POST", f"/{collection}/_bulk?refresh=wait_for", ndjson))
            if res.get("errors") is not False:
                raise _response_error()
            items = _as_list(res.get("items"))
            if len(items) != len(rows):
                raise _response_error()
            returned: set[str] = set()
            for item_val in items:
                item = _as_dict(item_val)
                if len(item) != 1:
                    raise _response_error()
                idx_obj = _as_dict(item.get("index"))
                rid = idx_obj.get("_id")
                if (
                    not isinstance(rid, str)
                    or rid not in ids
                    or rid in returned
                    or idx_obj.get("_index") != collection
                    or _nonempty(idx_obj.get("error"))
                ):
                    raise _response_error()
                returned.add(rid)
                if _as_int(idx_obj.get("status")) not in (200, 201):
                    raise _response_error()
            return

        if vtype == "QDRANT":
            res = _as_dict(
                self._qdrant(
                    self._call_http(vtype, url, cred, "PUT", f"/collections/{collection}/points?wait=true", {"points": list(points)})
                ).get("result")
            )
            if res.get("status") != "completed":
                raise _response_error()
            return

        if vtype == "MILVUS":
            res = _as_dict(
                self._milvus(
                    self._call_http(
                        vtype, url, cred, "POST", "/v2/vectordb/entities/upsert", {"collectionName": collection, "data": rows}
                    )
                )
            )
            if (
                _as_int(res.get("upsertCount")) != len(points)
                or _nonempty(res.get("error_index"))
                or _nonempty(res.get("errIndex"))
                or _nonempty(res.get("errors"))
            ):
                raise _response_error()
            return

        if vtype == "WEAVIATE":
            results = _as_list(self._call_http(vtype, url, cred, "POST", "/v1/batch/objects", {"objects": rows}))
            if len(results) != len(rows):
                raise _response_error()
            returned = set()
            for row_val in results:
                row_obj = self._weaviate(row_val)
                res_obj = _as_dict(row_obj.get("result"))
                rid = row_obj.get("id")
                if (
                    not isinstance(rid, str)
                    or rid not in ids
                    or rid in returned
                    or res_obj.get("status") != "SUCCESS"
                    or _nonempty(res_obj.get("errors"))
                ):
                    raise _response_error()
                returned.add(rid)

    def count(self, config: Mapping[str, Any], collection: str, document_id: str, version: int) -> int:
        """精确统计指定文档版本的向量点数；缺集合返回 0。"""
        vtype, url, cred, pg_cred = self._connection(config, collection)
        if not document_id or not document_id.strip() or len(document_id) > 128 or version <= 0:
            raise _invalid("向量计数文档或版本不合法")

        if vtype == "PGVECTOR":
            assert pg_cred is not None
            result = self._postgres(url, pg_cred).count(collection, document_id, version)
        elif vtype == "QDRANT":
            resp = self._call_http(
                vtype,
                url,
                cred,
                "POST",
                f"/collections/{collection}/points/count",
                {
                    "exact": True,
                    "filter": {
                        "must": [
                            {"key": "documentId", "match": {"value": document_id}},
                            {"key": "sourceVersion", "match": {"value": version}},
                        ]
                    },
                },
                missing_allowed=True,
            )
            result = 0 if resp is None else _as_int(_as_dict(self._qdrant(resp).get("result")).get("count"))
        elif vtype == "ELASTICSEARCH":
            resp = self._call_http(
                vtype,
                url,
                cred,
                "POST",
                f"/{collection}/_count",
                {
                    "query": {
                        "bool": {
                            "filter": [
                                {"term": {"documentId": document_id}},
                                {"term": {"sourceVersion": version}},
                            ]
                        }
                    }
                },
                missing_allowed=True,
            )
            if resp is None:
                result = 0
            else:
                es_obj = self._es(resp)
                if _as_int(_as_dict(es_obj.get("_shards")).get("failed")) != 0:
                    raise _response_error()
                result = _as_int(es_obj.get("count"))
        elif vtype == "MILVUS":
            if not self._milvus_exists(url, cred, collection):
                result = 0
            else:
                rows = _as_list(
                    self._milvus(
                        self._call_http(
                            vtype,
                            url,
                            cred,
                            "POST",
                            "/v2/vectordb/entities/query",
                            {
                                "collectionName": collection,
                                "filter": f"documentId == {json.dumps(document_id)} and sourceVersion == {version}",
                                "outputFields": ["count(*)"],
                                "consistencyLevel": "Strong",
                            },
                        )
                    )
                )
                if len(rows) != 1:
                    raise _response_error()
                result = _as_int(_as_dict(rows[0]).get("count(*)"))
        else:
            cname = _weaviate_class(collection)
            schema = self._call_http(vtype, url, cred, "GET", f"/v1/schema/{cname}", missing_allowed=True)
            if schema is None:
                result = 0
            else:
                self._weaviate(schema)
                gql = (
                    "{Aggregate{"
                    + cname
                    + "(where:{operator:And,operands:["
                    + "{path:[\"documentId\"],operator:Equal,valueText:"
                    + json.dumps(document_id)
                    + "},{path:[\"sourceVersion\"],operator:Equal,valueInt:"
                    + str(version)
                    + "}]}){meta{count}}}}"
                )
                res = self._weaviate(self._call_http(vtype, url, cred, "POST", "/v1/graphql", {"query": gql}))
                rows = _as_list(_as_dict(_as_dict(res.get("data")).get("Aggregate")).get(cname))
                if len(rows) != 1:
                    raise _response_error()
                result = _as_int(_as_dict(_as_dict(rows[0]).get("meta")).get("count"))

        if result < 0:
            raise _response_error()
        return result

    def search(
        self,
        config: Mapping[str, Any],
        collection: str,
        vector: Sequence[float],
        document_id: str,
        version: int,
        top_k: int,
    ) -> list[dict[str, Any]]:
        """按文档与来源版本过滤检索；仅返回 {id, score}，绝不透传远端正文。"""
        vtype, url, cred, pg_cred = self._connection(config, collection)
        vec = _validate_vector(list(vector))
        if not document_id or not document_id.strip() or len(document_id) > 128 or version <= 0 or top_k <= 0:
            raise _invalid("向量检索文档、版本或数量不合法")

        if vtype == "PGVECTOR":
            assert pg_cred is not None
            rows: list[Any] = self._postgres(url, pg_cred).search(collection, vec, document_id, version, top_k)
        elif vtype == "ELASTICSEARCH":
            es_query = {
                "script_score": {
                    "query": {
                        "bool": {
                            "filter": [
                                {"term": {"documentId": document_id}},
                                {"term": {"sourceVersion": version}},
                            ]
                        }
                    },
                    "script": {
                        "source": "cosineSimilarity(params.queryVector, 'vector') + 1.0",
                        "params": {"queryVector": vec},
                    },
                }
            }
            res = self._es(
                self._call_http(
                    vtype,
                    url,
                    cred,
                    "POST",
                    f"/{collection}/_search",
                    {"size": top_k, "_source": False, "track_total_hits": False, "query": es_query},
                )
            )
            if res.get("timed_out") is not False or _as_int(_as_dict(res.get("_shards")).get("failed")) != 0:
                raise _response_error()
            rows = _as_list(_as_dict(res.get("hits")).get("hits"))
        elif vtype == "QDRANT":
            rows = _as_list(
                self._qdrant(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "POST",
                        f"/collections/{collection}/points/search",
                        {
                            "vector": vec,
                            "limit": top_k,
                            "with_payload": False,
                            "filter": {
                                "must": [
                                    {"key": "documentId", "match": {"value": document_id}},
                                    {"key": "sourceVersion", "match": {"value": version}},
                                ]
                            },
                        },
                    )
                ).get("result")
            )
        elif vtype == "MILVUS":
            rows = _as_list(
                self._milvus(
                    self._call_http(
                        vtype,
                        url,
                        cred,
                        "POST",
                        "/v2/vectordb/entities/search",
                        {
                            "collectionName": collection,
                            "data": [vec],
                            "annsField": "vector",
                            "limit": top_k,
                            "filter": f"documentId == {json.dumps(document_id)} and sourceVersion == {version}",
                            "outputFields": ["id"],
                            "consistencyLevel": "Strong",
                            "searchParams": {"metricType": "COSINE", "params": {}},
                        },
                    )
                )
            )
        else:
            cname = _weaviate_class(collection)
            gql = (
                "{Get{"
                + cname
                + "(nearVector:{vector:"
                + json.dumps(vec)
                + "},limit:"
                + str(top_k)
                + ",where:{operator:And,operands:["
                + "{path:[\"documentId\"],operator:Equal,valueText:"
                + json.dumps(document_id)
                + "},{path:[\"sourceVersion\"],operator:Equal,valueInt:"
                + str(version)
                + "}]}){_additional{id distance}}}}"
            )
            res = self._weaviate(self._call_http(vtype, url, cred, "POST", "/v1/graphql", {"query": gql}))
            rows = _as_list(_as_dict(_as_dict(res.get("data")).get("Get")).get(cname))

        if len(rows) > top_k:
            raise _response_error()
        hits: list[dict[str, Any]] = []
        seen: set[str] = set()
        for row in rows:
            hit = _as_dict(row)
            if vtype == "WEAVIATE":
                hit = _as_dict(hit.get("_additional"))
            id_key = "_id" if vtype == "ELASTICSEARCH" else "id"
            rid = hit.get(id_key)
            if not isinstance(rid, str) or not _UUID_RE.match(rid) or rid in seen:
                raise _response_error()
            seen.add(rid)
            score_key = "_score" if vtype == "ELASTICSEARCH" else ("score" if vtype in ("QDRANT", "PGVECTOR") else "distance")
            raw_score = hit.get(score_key)
            if isinstance(raw_score, bool) or not isinstance(raw_score, (int, float)) or not math.isfinite(float(raw_score)):
                raise _response_error()
            val = float(raw_score)
            similarity = 1.0 - val if vtype == "WEAVIATE" else (val - 1.0 if vtype == "ELASTICSEARCH" else val)
            hits.append({"id": rid, "score": similarity})
        return hits

    def delete(self, config: Mapping[str, Any], collection: str | None) -> None:
        """幂等删除本平台自有集合；不存在视为成功，其他失败向上抛出。"""
        if not collection or not collection.strip():
            return
        vtype, url, cred, pg_cred = self._connection(config, collection)
        if vtype == "PGVECTOR":
            assert pg_cred is not None
            self._postgres(url, pg_cred).delete(collection)
        elif vtype == "ELASTICSEARCH":
            res = self._call_http(vtype, url, cred, "DELETE", f"/{collection}", missing_allowed=True)
            if res is not None and self._es(res).get("acknowledged") is not True:
                raise _response_error()
        elif vtype == "QDRANT":
            res = self._call_http(vtype, url, cred, "DELETE", f"/collections/{collection}", missing_allowed=True)
            if res is not None:
                deleted = self._qdrant(res).get("result")
                if deleted is not True:
                    if deleted is not False or self._call_http(vtype, url, cred, "GET", f"/collections/{collection}", missing_allowed=True) is not None:
                        raise _response_error()
        elif vtype == "MILVUS":
            if self._milvus_exists(url, cred, collection):
                self._milvus(
                    self._call_http(vtype, url, cred, "POST", "/v2/vectordb/collections/drop", {"collectionName": collection})
                )
        else:
            res = self._call_http(vtype, url, cred, "DELETE", f"/v1/schema/{_weaviate_class(collection)}", missing_allowed=True)
            if res is not None:
                self._weaviate(res)
