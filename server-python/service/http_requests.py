"""独立只读 HTTP 请求能力服务（对齐 Java HttpRequestDefinition / HttpRequestCredentials / HttpRequestService）。"""

from __future__ import annotations

import base64
from copy import deepcopy
from dataclasses import dataclass
from hashlib import md5, sha256
import hmac
import json
import logging
import math
import os
from pathlib import Path
import re
import secrets
from time import perf_counter, time_ns
from typing import Any
from urllib.parse import quote, urlencode, urlsplit
from uuid import uuid4

import httpx
from jsonschema import Draft202012Validator
from referencing import Registry, Resource
from sqlalchemy import text
import yaml

from repository.bootstrap import lock
from repository.model_resources import directory_row
from service.local_session import SessionError
from service.tool_schema import DIALECT, validate_schema

LOG = logging.getLogger(__name__)

# 供 integrator 接入 repository/model_resources.py 的字段与表映射定义（对齐 db/017_http_request_capability.sql）
HTTP_REQUEST_TABLE = 'http_request_definition'
HTTP_REQUEST_FIELDS = {
    'method': 'http_method',
    'url': 'url',
    'timeoutSeconds': 'timeout_seconds',
    'bodyEncoding': 'body_encoding',
    'headers': 'headers',
    'body': 'body',
    'inputSchema': 'input_schema',
    'parameterMapping': 'parameter_mapping',
    'outputMapping': 'output_mapping',
    'outputSchema': 'output_schema',
    'responseType': 'response_type',
    'successStatusCodes': 'success_status_codes',
    'successCondition': 'success_condition',
    'authMode': 'auth_mode',
    'readOnly': 'read_only',
}
HTTP_REQUEST_JSON_FIELDS = frozenset({
    'headers',
    'body',
    'inputSchema',
    'parameterMapping',
    'outputMapping',
    'outputSchema',
    'successStatusCodes',
    'successCondition',
})

ALLOWED_METHODS = frozenset({'GET', 'POST', 'HEAD', 'OPTIONS'})
ALLOWED_LOCATIONS = frozenset({'path', 'query', 'header', 'body'})
ALLOWED_ENCODINGS = frozenset({'NONE', 'JSON', 'FORM'})
ALLOWED_AUTH_MODES = frozenset({'NONE', 'HEADERS', 'GIMS'})
ALLOWED_RESPONSE_TYPES = frozenset({'JSON', 'TEXT', 'EMPTY'})

SYSTEM_HEADERS = frozenset({
    'host', 'connection', 'content-length', 'content-type', 'transfer-encoding',
    'upgrade', 'expect', 'trailer', 'te', 'cookie', 'forwarded',
    'x-user-id', 'x-tenant-id', 'x-run-id', 'x-trace-id', 'x-request-id',
})
AUTH_HEADERS = frozenset({
    'authorization', 'proxy-authorization', 'ak', 'timestamp',
    'signature', 'api-key', 'x-api-key', 'x-internal-token',
})

HEADER_NAME_RE = re.compile(r"^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
PATH_PARAM_RE = re.compile(r'\{([A-Za-z0-9_]+)\}')
INVALID_TILDE_RE = re.compile(r'~(?![01])')

CALLER_HEADER = 'x-agentPlatform-user'
MAX_RESPONSE_BYTES = 1024 * 1024  # 响应读取严格上限 1 MiB
EMPTY_SCHEMA: dict[str, Any] = {'type': 'object', 'properties': {}}

_DOCUMENTATION_KEYS = frozenset({'description', 'title', 'examples'})
_SCHEMA_MAPS = frozenset({'properties', 'patternProperties', '$defs', 'dependentSchemas', 'definitions'})
_SCHEMA_CHILDREN = frozenset({
    'items', 'contains', 'not', 'if', 'then', 'else',
    'additionalProperties', 'unevaluatedProperties', 'propertyNames', 'contentSchema',
})
_SCHEMA_LISTS = frozenset({'allOf', 'anyOf', 'oneOf', 'prefixItems'})


# ---------------------------------------------------------------------------
# 纯 Python AES-256-GCM（与 Java CredentialCipher 逐字节兼容，零第三方加密依赖）
# ---------------------------------------------------------------------------

_AES_SBOX = (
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
_AES_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)


def _xtime(value: int) -> int:
    return ((value << 1) ^ 0x1B) & 0xFF if value & 0x80 else (value << 1)


def _aes256_expand_key(key: bytes) -> list[list[int]]:
    """展开 32 字节密钥为 AES-256 所需的 15 个 16 字节轮密钥。"""
    words = [list(key[i:i + 4]) for i in range(0, 32, 4)]
    for i in range(8, 60):
        temp = list(words[i - 1])
        if i % 8 == 0:
            temp = [_AES_SBOX[b] for b in (temp[1], temp[2], temp[3], temp[0])]
            temp[0] ^= _AES_RCON[(i // 8) - 1]
        elif i % 8 == 4:
            temp = [_AES_SBOX[b] for b in temp]
        prev = words[i - 8]
        words.append([prev[j] ^ temp[j] for j in range(4)])
    round_keys: list[list[int]] = []
    for r in range(15):
        block: list[int] = []
        for w in words[r * 4:(r + 1) * 4]:
            block.extend(w)
        round_keys.append(block)
    return round_keys


def _aes256_encrypt_block(block: bytes, round_keys: list[list[int]]) -> bytes:
    """加密单个 16 字节分组（FIPS-197）。"""
    state = [block[i] ^ round_keys[0][i] for i in range(16)]
    for r in range(1, 15):
        # SubBytes
        s = [_AES_SBOX[b] for b in state]
        # ShiftRows（按列优先存储：索引 col*4 + row）
        shifted = [
            s[0], s[5], s[10], s[15],
            s[4], s[9], s[14], s[3],
            s[8], s[13], s[2], s[7],
            s[12], s[1], s[6], s[11],
        ]
        if r < 14:
            # MixColumns
            mixed = [0] * 16
            for col in range(4):
                idx = col * 4
                a0, a1, a2, a3 = shifted[idx], shifted[idx + 1], shifted[idx + 2], shifted[idx + 3]
                t = a0 ^ a1 ^ a2 ^ a3
                mixed[idx] = a0 ^ t ^ _xtime(a0 ^ a1)
                mixed[idx + 1] = a1 ^ t ^ _xtime(a1 ^ a2)
                mixed[idx + 2] = a2 ^ t ^ _xtime(a2 ^ a3)
                mixed[idx + 3] = a3 ^ t ^ _xtime(a3 ^ a0)
            shifted = mixed
        rk = round_keys[r]
        state = [shifted[i] ^ rk[i] for i in range(16)]
    return bytes(state)


def _gf128_mul(x: int, y: int) -> int:
    """GF(2^128) 乘法（NIST SP 800-38D 多项式 x^128 + x^7 + x^2 + x + 1）。"""
    z = 0
    v = y
    for i in range(127, -1, -1):
        if (x >> i) & 1:
            z ^= v
        if v & 1:
            v = (v >> 1) ^ 0xE1000000000000000000000000000000
        else:
            v >>= 1
    return z


def _ghash(h_int: int, aad: bytes, ciphertext: bytes) -> bytes:
    """计算 GCM GHASH 认证摘要。"""
    y = 0
    for segment in (aad, ciphertext):
        pad = (-len(segment)) % 16
        padded = segment + (b'\x00' * pad)
        for offset in range(0, len(padded), 16):
            block_int = int.from_bytes(padded[offset:offset + 16], 'big')
            y = _gf128_mul(y ^ block_int, h_int)
    lengths = (len(aad) * 8).to_bytes(8, 'big') + (len(ciphertext) * 8).to_bytes(8, 'big')
    y = _gf128_mul(y ^ int.from_bytes(lengths, 'big'), h_int)
    return y.to_bytes(16, 'big')


def _gctr(round_keys: list[list[int]], icb: bytes, data: bytes) -> bytes:
    """计算 GCM GCTR 模式加解密字节流。"""
    if not data:
        return b''
    out = bytearray()
    prefix = icb[:12]
    counter = int.from_bytes(icb[12:], 'big')
    for offset in range(0, len(data), 16):
        cb = prefix + counter.to_bytes(4, 'big')
        ks = _aes256_encrypt_block(cb, round_keys)
        chunk = data[offset:offset + 16]
        out.extend(chunk[i] ^ ks[i] for i in range(len(chunk)))
        counter = (counter + 1) & 0xFFFFFFFF
    return bytes(out)


def _aes256_gcm_encrypt(key: bytes, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
    """执行 AES-256-GCM 加密，返回 ciphertext || tag16。"""
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # type: ignore
        return AESGCM(key).encrypt(nonce, plaintext, aad)
    except ImportError:
        pass
    round_keys = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(b'\x00' * 16, round_keys), 'big')
    j0 = nonce + b'\x00\x00\x00\x01'
    icb = nonce + b'\x00\x00\x00\x02'
    ciphertext = _gctr(round_keys, icb, plaintext)
    s_block = _ghash(h_int, aad, ciphertext)
    tag_mask = _aes256_encrypt_block(j0, round_keys)
    tag = bytes(s_block[i] ^ tag_mask[i] for i in range(16))
    return ciphertext + tag


def _aes256_gcm_decrypt(key: bytes, nonce: bytes, ciphertext_and_tag: bytes, aad: bytes) -> bytes:
    """执行 AES-256-GCM 解密并校验 128 位认证标签。"""
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # type: ignore
        return AESGCM(key).decrypt(nonce, ciphertext_and_tag, aad)
    except ImportError:
        pass
    if len(ciphertext_and_tag) < 16:
        raise ValueError('密文长度不足')
    ciphertext = ciphertext_and_tag[:-16]
    tag = ciphertext_and_tag[-16:]
    round_keys = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(b'\x00' * 16, round_keys), 'big')
    j0 = nonce + b'\x00\x00\x00\x01'
    icb = nonce + b'\x00\x00\x00\x02'
    s_block = _ghash(h_int, aad, ciphertext)
    tag_mask = _aes256_encrypt_block(j0, round_keys)
    expected_tag = bytes(s_block[i] ^ tag_mask[i] for i in range(16))
    if not hmac.compare_digest(tag, expected_tag):
        raise ValueError('GCM 认证标签校验失败')
    return _gctr(round_keys, icb, ciphertext)


def _discover_default_encryption_key() -> str:
    """从环境变量或本地私有配置文件读取默认凭证主密钥。"""
    env_key = os.getenv('PLATFORM_CREDENTIALS_ENCRYPTION_KEY', '').strip()
    if env_key:
        return env_key
    root = Path(__file__).resolve().parents[2]
    local_file = root / 'config' / 'credentials.local.yml'
    if local_file.is_file():
        try:
            loaded = yaml.safe_load(local_file.read_text(encoding='utf-8')) or {}
            key = (loaded.get('platform') or {}).get('credentials', {}).get('encryption-key')
            if isinstance(key, str) and key.strip():
                return key.strip()
        except Exception:
            return ''
    return ''


class CredentialCipher:
    """AES-256-GCM 凭证加解密器（对齐 Java CredentialCipher，v1 前缀 + AAD 绑定）。"""

    def __init__(self, configured_key: str | None = None):
        self._configured_key = (
            configured_key if configured_key is not None else _discover_default_encryption_key()
        )

    def _key_bytes(self) -> bytes:
        raw = (self._configured_key or '').strip()
        if not raw:
            raise SessionError(
                503,
                'SECRET_ENCRYPTION_NOT_CONFIGURED',
                '请在config/credentials.local.yml中配置platform.credentials.encryption-key（Base64编码的32字节主密钥）',
            )
        try:
            decoded = base64.b64decode(raw, validate=True)
        except Exception:
            decoded = b''
        if len(decoded) != 32:
            raise SessionError(
                503,
                'SECRET_ENCRYPTION_NOT_CONFIGURED',
                '凭证主密钥格式无效，须为Base64编码的32字节密钥',
            )
        return decoded

    def encrypt(self, name: str, value: str) -> str:
        key = self._key_bytes()
        try:
            nonce = secrets.token_bytes(12)
            encrypted = _aes256_gcm_encrypt(key, nonce, value.encode('utf-8'), name.encode('utf-8'))
            return 'v1:' + base64.b64encode(nonce + encrypted).decode('ascii')
        except SessionError:
            raise
        except Exception:
            raise SessionError(500, 'SECRET_ENCRYPTION_FAILED', '凭证加密失败') from None

    def decrypt(self, name: str, value: str | None) -> str:
        key = self._key_bytes()
        try:
            if not isinstance(value, str) or not value.startswith('v1:'):
                raise ValueError('密文格式缺少 v1: 前缀')
            payload = base64.b64decode(value[3:], validate=True)
            if len(payload) < 28:
                raise ValueError('密文载荷长度不足')
            plaintext = _aes256_gcm_decrypt(key, payload[:12], payload[12:], name.encode('utf-8'))
            return plaintext.decode('utf-8')
        except SessionError:
            raise
        except Exception:
            raise SessionError(
                500, 'SECRET_DECRYPTION_FAILED', '凭证解密失败，请核对配置文件中的主密钥'
            ) from None


# ---------------------------------------------------------------------------
# 通用校验与 Schema 辅助（同时供 http_requests 与 capabilities 复用）
# ---------------------------------------------------------------------------


def _invalid(message: str) -> SessionError:
    return SessionError(422, 'VALIDATION_FAILED', message)


def _text(mapping: dict[str, Any], key: str, fallback: str = '') -> str:
    value = mapping.get(key)
    if value is None:
        return fallback
    text_val = str(value)
    return text_val if text_val.strip() else fallback


def _as_dict(mapping: dict[str, Any], key: str) -> dict[str, Any]:
    value = mapping.get(key)
    return dict(value) if isinstance(value, dict) else {}


def _is_strict_int(value: Any) -> bool:
    if isinstance(value, bool):
        return False
    if isinstance(value, int):
        return True
    if isinstance(value, float):
        return math.isfinite(value) and value.is_integer()
    return False


def parse_http_uri(value: str):
    """校验不含凭证和片段的 HTTP(S) URL，对齐 Java CapabilitySupport.httpUri。"""
    if not isinstance(value, str) or not value.strip():
        raise _invalid('必须配置不含凭证的HTTP(S)地址')
    if any(ch.isspace() for ch in value):
        raise _invalid('必须配置不含凭证的HTTP(S)地址')
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError:
        raise _invalid('必须配置不含凭证的HTTP(S)地址') from None
    if (
        parsed.scheme not in ('http', 'https')
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.fragment != ''
        or '#' in value
    ):
        raise _invalid('必须配置不含凭证的HTTP(S)地址')
    if port is not None and not (1 <= port <= 65535):
        raise _invalid('必须配置不含凭证的HTTP(S)地址')
    return parsed


def normalize_origin(parsed_or_url: Any) -> str:
    """规范化为精确源 scheme://host[:port]（host 小写，省略默认端口 80/443）。"""
    parsed = parse_http_uri(parsed_or_url) if isinstance(parsed_or_url, str) else parsed_or_url
    port = parsed.port
    default_port = port is None or (port == 443 if parsed.scheme == 'https' else port == 80)
    host = (parsed.hostname or '').lower()
    if ':' in host and not host.startswith('['):
        host = f'[{host}]'
    return f'{parsed.scheme}://{host}' + ('' if default_port else f':{port}')


def parse_allowed_origins(allowed_origins: str | set[str] | list[str] | tuple[str, ...] | None) -> frozenset[str]:
    """解析部署登记的精确允许源列表；空列表拒绝全部出站请求。"""
    if allowed_origins is None:
        raw_env = os.getenv('PLATFORM_HTTP_REQUESTS_ALLOWED_ORIGINS', '')
        items = [part.strip() for part in raw_env.split(',') if part.strip()]
    elif isinstance(allowed_origins, str):
        items = [part.strip() for part in allowed_origins.split(',') if part.strip()]
    else:
        items = [str(part).strip() for part in allowed_origins if str(part).strip()]
    normalized: set[str] = set()
    for item in items:
        parsed = parse_http_uri(item)
        if (parsed.path not in ('', '/')) or parsed.query != '' or '?' in item:
            raise ValueError('HTTP 请求允许地址须为 scheme://host[:port]')
        normalized.add(normalize_origin(parsed))
    return frozenset(normalized)


def parse_template_uri(template: str):
    """校验 HTTP_REQUEST URL 模板：仅路径允许 {param} 占位符，禁止查询串。"""
    if not isinstance(template, str) or not template.strip():
        raise _invalid('必须配置不含凭证的HTTP(S)地址')
    replaced = PATH_PARAM_RE.sub('parameter', template)
    target = parse_http_uri(replaced)
    scheme_pos = template.find('://')
    path_pos = template.find('/', scheme_pos + 3) if scheme_pos >= 0 else -1
    authority_part = template if path_pos < 0 else template[:path_pos]
    if target.query != '' or '?' in template or '{' in authority_part or '}' in authority_part:
        raise _invalid('服务地址只支持路径变量，查询参数请在请求映射配置')
    return target


def parse_json_pointer(value: Any) -> list[str]:
    """校验并拆分 RFC 6901 JSON Pointer（必须以 / 开头，转义仅允许 ~0/~1）。"""
    if not isinstance(value, str) or not value.startswith('/') or INVALID_TILDE_RE.search(value):
        raise _invalid('响应映射须使用 JSON Pointer')
    return [seg.replace('~1', '/').replace('~0', '~') for seg in value[1:].split('/')]


def resolve_json_pointer(data: Any, pointer: str) -> tuple[bool, Any]:
    """按 RFC 6901 JSON Pointer 取值，返回 (是否命中, 值)。"""
    if pointer == '':
        return True, data
    tokens = parse_json_pointer(pointer)
    current = data
    for token in tokens:
        if isinstance(current, dict):
            if token not in current:
                return False, None
            current = current[token]
        elif isinstance(current, list):
            if not token.isdigit() or (len(token) > 1 and token.startswith('0')):
                return False, None
            idx = int(token)
            if idx < 0 or idx >= len(current):
                return False, None
            current = current[idx]
        else:
            return False, None
    return True, current


def json_equals(left: Any, right: Any) -> bool:
    """严格保留 JSON 类型语义的值比较（数字 0 与布尔 False、字符串 '0' 均不等价）。"""
    if left is None or right is None:
        return left is right
    if isinstance(left, bool) or isinstance(right, bool):
        return isinstance(left, bool) and isinstance(right, bool) and left is right
    if isinstance(left, (int, float)) and isinstance(right, (int, float)):
        return left == right
    if type(left) is not type(right):
        return False
    if isinstance(left, list):
        return len(left) == len(right) and all(json_equals(a, b) for a, b in zip(left, right))
    if isinstance(left, dict):
        return left.keys() == right.keys() and all(json_equals(left[k], right[k]) for k in left)
    return left == right


def _compile_validator(schema: dict[str, Any]) -> Draft202012Validator:
    """以本地文档内引用编译 Draft 2020-12 校验器，不触发任何网络加载。"""
    origin = schema.get('$id') or 'urn:newplatform:schema'
    resource = Resource.from_contents({'$schema': DIALECT, **schema})
    registry = Registry().with_resource(origin, resource)
    return Draft202012Validator(schema, registry=registry)


def _find_anchor(schema: dict[str, Any], name: str) -> dict[str, Any] | None:
    if schema.get('$anchor') == name:
        return schema
    for key, value in schema.items():
        children: list[Any] = []
        if key in _SCHEMA_MAPS and isinstance(value, dict):
            children = list(value.values())
        elif key in _SCHEMA_LISTS and isinstance(value, list):
            children = value
        elif key in _SCHEMA_CHILDREN:
            children = [value]
        for child in children:
            if isinstance(child, dict):
                found = _find_anchor(child, name)
                if found is not None:
                    return found
    return None


def _default_parts(root: dict[str, Any], schema: dict[str, Any], refs: set[str]) -> list[dict[str, Any]]:
    parts = [schema]
    ref = schema.get('$ref')
    if isinstance(ref, str) and ref not in refs:
        refs.add(ref)
        fragment = urlsplit(ref).fragment
        if fragment == '' or fragment.startswith('/'):
            found, target = resolve_json_pointer(root, fragment)
            if found and isinstance(target, dict):
                parts.extend(_default_parts(root, target, refs))
        elif fragment:
            target = _find_anchor(root, fragment)
            if target is not None:
                parts.extend(_default_parts(root, target, refs))
    all_of = schema.get('allOf')
    if isinstance(all_of, list):
        for item in all_of:
            if isinstance(item, dict):
                parts.extend(_default_parts(root, item, set(refs)))
    return parts


def inherited_schema_definition(root: dict[str, Any], schema: dict[str, Any]) -> dict[str, Any]:
    """合并 $ref 与 allOf 的有效属性定义（对齐 ToolInputSchema.inheritedDefinition）。"""
    merged: dict[str, Any] = {}
    for part in _default_parts(root, schema, set()):
        for key, value in part.items():
            merged.setdefault(key, value)
    return merged


def _apply_defaults(root: dict[str, Any], schema: dict[str, Any], arguments: dict[str, Any], depth: int) -> dict[str, Any]:
    if depth > 64:
        raise _invalid('参数默认值嵌套过深，请检查递归定义')
    result = dict(arguments)
    for part in _default_parts(root, schema, set()):
        props = part.get('properties')
        if not isinstance(props, dict):
            continue
        for name, prop in props.items():
            if not isinstance(prop, dict):
                continue
            if name not in result:
                for definition in _default_parts(root, prop, set()):
                    if 'default' in definition:
                        result[name] = deepcopy(definition['default'])
                        break
            if name in result:
                result[name] = _apply_default_value(root, prop, result[name], depth + 1)
    return result


def _apply_default_value(root: dict[str, Any], schema: dict[str, Any], value: Any, depth: int) -> Any:
    if isinstance(value, dict):
        return _apply_defaults(root, schema, value, depth)
    if isinstance(value, list):
        items = value
        for part in _default_parts(root, schema, set()):
            item_schema = part.get('items')
            if isinstance(item_schema, dict):
                items = [_apply_default_value(root, item_schema, item, depth + 1) for item in items]
        return items
    return value


def configured_input_schema(config: dict[str, Any], fallback: dict[str, Any]) -> dict[str, Any]:
    """读取并校验 inputSchema；仅当省略/None/空对象时回退默认值。"""
    value = config.get('inputSchema')
    if value is None:
        return deepcopy(fallback)
    if not isinstance(value, dict):
        raise _invalid('输入参数Schema必须为对象')
    if not value:
        return deepcopy(fallback)
    validate_schema(value, output=False)
    return deepcopy(value)


def prepare_schema_arguments(schema: dict[str, Any], arguments: Any) -> dict[str, Any]:
    """按输入 Schema 补齐省略字段的默认值，并执行 Draft 2020-12 校验。"""
    if not isinstance(arguments, dict):
        raise _invalid('工具参数必须为对象')
    result = _apply_defaults(schema, schema, arguments, 0) if schema else dict(arguments)
    if not schema:
        return result
    validate_schema(schema, output=False)
    try:
        validator = _compile_validator(schema)
        errors = list(validator.iter_errors(result))
    except SessionError:
        raise
    except Exception:
        raise _invalid('输入参数Schema配置无效') from None
    if errors:
        summary = '; '.join(err.message for err in errors[:6]) or '参数不符合Schema'
        raise _invalid(summary)
    return result


def merge_documented_schema(baseline: dict[str, Any], config: dict[str, Any]) -> dict[str, Any]:
    """固定能力仅允许覆盖 description/title/examples 文档字段，禁止篡改参数契约。"""
    configured = configured_input_schema(config, baseline)
    return _merge_doc_node(baseline, configured)


def _merge_doc_node(baseline: dict[str, Any], configured: dict[str, Any]) -> dict[str, Any]:
    result = deepcopy(baseline)
    for key, value in configured.items():
        if key in _DOCUMENTATION_KEYS:
            result[key] = deepcopy(value)
            continue
        if key in _SCHEMA_MAPS and isinstance(value, dict):
            original = baseline.get(key) if isinstance(baseline.get(key), dict) else {}
            merged = deepcopy(original)
            for prop_name, prop_val in value.items():
                expected = original.get(prop_name)
                if not isinstance(expected, dict) or not isinstance(prop_val, dict):
                    if not json_equals(expected, prop_val):
                        raise _invalid('固定能力只允许修改参数说明：' + str(prop_name))
                else:
                    merged[prop_name] = _merge_doc_node(expected, prop_val)
            result[key] = merged
        elif key in _SCHEMA_CHILDREN and isinstance(value, dict) and isinstance(baseline.get(key), dict):
            result[key] = _merge_doc_node(baseline[key], value)
        elif (
            key in _SCHEMA_LISTS
            and isinstance(value, list)
            and isinstance(baseline.get(key), list)
            and len(value) == len(baseline[key])
        ):
            merged_list = []
            for orig_item, new_item in zip(baseline[key], value):
                if isinstance(orig_item, dict) and isinstance(new_item, dict):
                    merged_list.append(_merge_doc_node(orig_item, new_item))
                elif json_equals(orig_item, new_item):
                    merged_list.append(deepcopy(orig_item))
                else:
                    raise _invalid('固定能力只允许修改参数说明：' + key)
            result[key] = merged_list
        elif not json_equals(baseline.get(key), value):
            raise _invalid('固定能力只允许修改参数说明：' + key)
    return result


# ---------------------------------------------------------------------------
# HTTP 请求头校验、定义校验与请求构造（对齐 HttpRequestDefinition.java）
# ---------------------------------------------------------------------------


def validate_header_name(name: str, *, confidential: bool = False) -> None:
    if not isinstance(name, str):
        raise _invalid('请求头受平台保留，鉴权信息请在凭证配置中维护')
    key = name.lower()
    if (
        not HEADER_NAME_RE.match(name)
        or key in SYSTEM_HEADERS
        or key.startswith('x-forwarded-')
        or key == 'proxy-authorization'
        or (
            not confidential
            and (key in AUTH_HEADERS or 'token' in key or 'secret' in key or 'api-key' in key)
        )
    ):
        raise _invalid('请求头受平台保留，鉴权信息请在凭证配置中维护')


def validate_header_value(value: Any) -> str:
    if not isinstance(value, str) or len(value) > 16384 or any(ord(ch) < 32 or ord(ch) == 127 for ch in value):
        raise _invalid('请求头值须为有效文本')
    return value


def parse_headers(values: Any, *, confidential: bool = False) -> dict[str, str]:
    if values is None:
        return {}
    if not isinstance(values, dict):
        raise _invalid('headers 必须为对象')
    headers: dict[str, str] = {}
    for name, value in values.items():
        validate_header_name(str(name), confidential=confidential)
        lowered = str(name).lower()
        if lowered in headers:
            raise _invalid('请求头名称重复')
        headers[lowered] = validate_header_value(value)
    return headers


def http_request_method(config: dict[str, Any]) -> str:
    return _text(config, 'method', 'GET')


def http_request_auth_mode(config: dict[str, Any]) -> str:
    return _text(config, 'authMode', 'NONE')


def http_request_response_type(config: dict[str, Any]) -> str:
    return _text(config, 'responseType', 'EMPTY' if http_request_method(config) == 'HEAD' else 'JSON')


def http_request_body_encoding(config: dict[str, Any]) -> str:
    return _text(config, 'bodyEncoding', 'JSON' if http_request_method(config) == 'POST' else 'NONE')


def http_request_input_schema(config: dict[str, Any]) -> dict[str, Any]:
    return configured_input_schema(config, EMPTY_SCHEMA)


def require_gims_signing_authority(actor: dict[str, Any], config: dict[str, Any]) -> None:
    """GIMS 服务端签名仅允许真人平台管理员维护或执行。"""
    if http_request_auth_mode(config) == 'GIMS' and (not actor.get('platformAdmin') or bool(actor.get('apiKeyId'))):
        raise SessionError(403, 'HTTP_GIMS_ADMIN_REQUIRED', 'GIMS 服务端签名由平台管理员使用')


def _validate_scalar_or_scalar_list(value: Any) -> None:
    if isinstance(value, list):
        for item in value:
            if isinstance(item, (dict, list)):
                raise _invalid('查询参数和表单数组只支持标量元素')
    elif isinstance(value, dict):
        raise _invalid('查询参数和表单只支持标量或标量数组')


def validate_http_request_draft(config: dict[str, Any]) -> None:
    """草稿校验（允许未填写 URL，对齐 HttpRequestDefinition.validateDraft）。"""
    if not isinstance(config, dict):
        raise _invalid('config 必须为对象')
    if 'readOnly' in config and config.get('readOnly') is not True:
        raise _invalid('HTTP 请求能力须明确为只读查询')
    parse_headers(config.get('headers'), confidential=False)
    timeout = config.get('timeoutSeconds')
    if timeout is not None and (not _is_strict_int(timeout) or not 1 <= int(timeout) <= 60):
        raise _invalid('HTTP 请求超时须为 1 至 60 秒的整数')
    mappings = config.get('parameterMapping')
    if isinstance(mappings, dict):
        for key, rule in mappings.items():
            if isinstance(rule, dict) and rule.get('in') == 'header':
                target_name = rule.get('name')
                validate_header_name(str(key if target_name is None else target_name), confidential=False)
    url = _text(config, 'url', '')
    if url:
        parse_template_uri(url)


def validate_http_request_config(config: dict[str, Any]) -> None:
    """发布与试跑共用完整契约校验（对齐 HttpRequestDefinition.validate）。"""
    validate_http_request_draft(config)
    if config.get('readOnly') is not True:
        raise _invalid('须确认 HTTP 请求为只读查询')
    method = http_request_method(config)
    if method not in ALLOWED_METHODS:
        raise _invalid('请选择 GET、POST、HEAD 或 OPTIONS')
    encoding = http_request_body_encoding(config)
    if encoding not in ALLOWED_ENCODINGS or (method != 'POST' and encoding != 'NONE'):
        raise _invalid('仅 POST 查询支持 JSON 或表单请求体')
    auth = http_request_auth_mode(config)
    if auth not in ALLOWED_AUTH_MODES:
        raise _invalid('请选择有效鉴权方式')
    response_type = http_request_response_type(config)
    if response_type not in ALLOWED_RESPONSE_TYPES or (method == 'HEAD' and response_type != 'EMPTY'):
        raise _invalid('请选择有效响应类型，HEAD 使用空响应')

    template = _text(config, 'url', '')
    parse_template_uri(template)
    schema = http_request_input_schema(config)
    properties = _as_dict(schema, 'properties')
    mappings = _as_dict(config, 'parameterMapping')
    mapped_paths: set[str] = set()
    targets: set[str] = set()
    for param_key, rule in mappings.items():
        if param_key not in properties or not isinstance(rule, dict):
            raise _invalid('请求映射只能引用已声明参数')
        location = _text(rule, 'in', '')
        name = _text(rule, 'name', param_key)
        if location not in ALLOWED_LOCATIONS or not name.strip():
            raise _invalid('请求参数映射位置或名称无效')
        if location == 'header':
            validate_header_name(name, confidential=False)
        if location == 'path':
            mapped_paths.add(name)
        if location == 'body' and encoding == 'NONE':
            raise _invalid('当前请求方式没有请求体')
        target = name.lower() if location == 'header' else name
        signature = f'{location}:{target}'
        if signature in targets:
            raise _invalid('请求映射目标重复')
        targets.add(signature)

    placeholders = set(PATH_PARAM_RE.findall(template))
    if placeholders != mapped_paths:
        raise _invalid('地址占位符须与 Path 参数映射一一对应')

    body = _as_dict(config, 'body')
    if body and encoding == 'NONE':
        raise _invalid('当前请求方式没有请求体')
    if encoding == 'FORM':
        for val in body.values():
            _validate_scalar_or_scalar_list(val)

    statuses = config.get('successStatusCodes')
    if statuses is not None:
        if not isinstance(statuses, list) or any(
            not _is_strict_int(code) or not 100 <= int(code) <= 599 for code in statuses
        ):
            raise _invalid('成功状态码必须为 100 至 599 的整数数组')

    condition = _as_dict(config, 'successCondition')
    output_mapping = _as_dict(config, 'outputMapping')
    if (condition or output_mapping) and response_type != 'JSON':
        raise _invalid('业务成功条件和结果字段映射需要 JSON 响应')
    if condition:
        parse_json_pointer(condition.get('pointer'))
        if 'equals' not in condition:
            raise _invalid('业务成功条件须配置比较值')
    for pointer_value in output_mapping.values():
        parse_json_pointer(pointer_value)

    validate_schema(config.get('outputSchema'), output=True)


def _scalar_to_text(value: Any) -> str:
    if value is None:
        return ''
    if isinstance(value, bool):
        return 'true' if value else 'false'
    return str(value)


def _encode_uri_component(text_value: str) -> str:
    return quote(text_value, safe='')


def _append_pairs(destination: list[str], name: str, value: Any, *, form: bool) -> None:
    _validate_scalar_or_scalar_list(value)
    values = value if isinstance(value, list) else [value]
    for element in values:
        rendered = _scalar_to_text(element)
        if form:
            destination.append(urlencode([(name, rendered)]))
        else:
            destination.append(f'{_encode_uri_component(name)}={_encode_uri_component(rendered)}')


@dataclass(frozen=True)
class PreparedHttpRequest:
    url: str
    origin: str
    method: str
    headers: dict[str, str]
    content_type: str
    body: str
    timeout_seconds: int


def prepare_http_request(config: dict[str, Any], arguments: Any) -> PreparedHttpRequest:
    """按参数 Schema 校验、补默认值并构造出站 HTTP 请求（对齐 HttpRequestDefinition.prepare）。"""
    schema = _as_dict(config, 'inputSchema')
    prepared_args = prepare_schema_arguments(schema, arguments)
    declared = set(_as_dict(schema, 'properties').keys())
    if not set(prepared_args.keys()).issubset(declared):
        raise _invalid('请求含未声明的参数')

    url = _text(config, 'url', '')
    encoding = http_request_body_encoding(config)
    headers = parse_headers(config.get('headers'), confidential=False)
    body = deepcopy(_as_dict(config, 'body'))
    mappings = _as_dict(config, 'parameterMapping')
    query_pairs: list[str] = []

    for key, value in prepared_args.items():
        rule = mappings.get(key) if isinstance(mappings.get(key), dict) else {}
        target_name = _text(rule, 'name', key)
        location = _text(rule, 'in', 'query' if encoding == 'NONE' else 'body')
        if location == 'path':
            segment = _scalar_to_text(value)
            if (
                not isinstance(value, (str, int, float, bool))
                or segment in ('', '.', '..')
                or '/' in segment
                or '\\' in segment
                or '%' in segment
            ):
                raise _invalid('路径参数须为单个有效路径段')
            url = url.replace('{' + target_name + '}', _encode_uri_component(segment))
        elif location == 'query':
            _append_pairs(query_pairs, target_name, value, form=False)
        elif location == 'header':
            headers[target_name.lower()] = validate_header_value(value)
        elif location == 'body':
            body[target_name] = value
        else:
            raise _invalid('请求参数映射位置无效')

    if '{' in url or '}' in url:
        raise _invalid('请求缺少路径参数')
    final_url = f'{url}?{"&".join(query_pairs)}' if query_pairs else url
    parsed = parse_http_uri(final_url)

    content_type = ''
    payload = ''
    if encoding == 'JSON':
        content_type = 'application/json'
        payload = json.dumps(body, ensure_ascii=False)
    elif encoding == 'FORM':
        content_type = 'application/x-www-form-urlencoded'
        form_pairs: list[str] = []
        for field_name, field_value in body.items():
            _append_pairs(form_pairs, str(field_name), field_value, form=True)
        payload = '&'.join(form_pairs)

    timeout_raw = config.get('timeoutSeconds', 30)
    timeout_seconds = int(timeout_raw) if _is_strict_int(timeout_raw) else 30
    return PreparedHttpRequest(
        url=final_url,
        origin=normalize_origin(parsed),
        method=http_request_method(config),
        headers=headers,
        content_type=content_type,
        body=payload,
        timeout_seconds=timeout_seconds,
    )


# ---------------------------------------------------------------------------
# 凭证绑定、资源快照加载与 GIMS 签名
# ---------------------------------------------------------------------------


def _credential_binding_name(resource_id: str, config: dict[str, Any]) -> str:
    template = _text(config, 'url', '')
    uri = parse_template_uri(template)
    scheme_pos = template.find('://')
    path_start = template.find('/', scheme_pos + 3) if scheme_pos >= 0 else -1
    path = '/' if path_start < 0 else template[path_start:]
    binding = f'{resource_id}\n{normalize_origin(uri)}\n{path}'
    return 'http-request-' + sha256(binding.encode('utf-8')).hexdigest()


def _load_credential_row(db, name: str) -> str | None:
    return db.execute(
        text('SELECT encrypted_value FROM newplatform.platform_credential WHERE name=:name'),
        {'name': name},
    ).scalar_one_or_none()


def _upsert_credential_row(db, name: str, encrypted_value: str) -> None:
    lock(db, 'credential:' + name)
    existing = _load_credential_row(db, name)
    if existing is None:
        db.execute(
            text('INSERT INTO newplatform.platform_credential (name, encrypted_value) VALUES (:name, :value)'),
            {'name': name, 'value': encrypted_value},
        )
    else:
        db.execute(
            text(
                'UPDATE newplatform.platform_credential '
                'SET encrypted_value=:value, row_version=row_version+1, updated_at=CURRENT_TIMESTAMP '
                'WHERE name=:name'
            ),
            {'name': name, 'value': encrypted_value},
        )


def load_http_request_revision(db, revision_id: str) -> dict[str, Any] | None:
    """独立读取 HTTP_REQUEST 修订快照，无需依赖 repository/model_resources.py 的表白名单改动。"""
    row = db.execute(
        text("""
            SELECT r.id, r.resource_id, r.resource_type, r.published_version, r.source_status,
                   r.name, r.description, r.category, r.emoji, r.version_notes,
                   r.owner_org_id, r.owner_org_literal,
                   h.http_method, h.url, h.timeout_seconds, h.body_encoding, h.headers,
                   h."body" AS body_json, h.input_schema, h.parameter_mapping, h.output_mapping,
                   h.output_schema, h.response_type, h.success_status_codes, h.success_condition,
                   h.auth_mode, h.read_only, h.configured_fields, h.blank_references
            FROM newplatform.asset_revision r
            LEFT JOIN newplatform.http_request_definition h
              ON h.revision_id = r.id AND h.status_cd = 'VALID'
            WHERE r.id = :id AND r.status_cd = 'VALID'
        """),
        {'id': revision_id},
    ).mappings().first()
    if row is None:
        return None
    config: dict[str, Any] = dict.fromkeys(json.loads(row['configured_fields'] or '[]'))
    config.update(dict.fromkeys(json.loads(row['blank_references'] or '[]'), ''))
    column_map = {**HTTP_REQUEST_FIELDS, 'body': 'body_json'}
    for key, col in column_map.items():
        val = row.get(col)
        if val is not None:
            config[key] = json.loads(val) if key in HTTP_REQUEST_JSON_FIELDS and isinstance(val, str) else val
    return {
        'id': row['resource_id'],
        'type': row['resource_type'],
        'status': row['source_status'],
        'publishedVersion': row['published_version'] or 0,
        'name': row['name'] or '',
        'description': row['description'] or '',
        'config': config,
    }


def _require_human(actor: dict[str, Any]) -> None:
    if actor.get('apiKeyId') or str(actor.get('userId') or '').startswith('api-key:'):
        raise SessionError(403, 'PERMISSION_DENIED', '当前接口仅接受真人会话身份')


def _resolve_caller_user_name(db, actor: dict[str, Any]) -> str:
    """获取当前真人执行主体的 userName（缺少时返回 424 HTTP_CALLER_USER_NAME_UNAVAILABLE）。"""
    direct = str(actor.get('userName') or '').strip()
    if direct:
        return direct
    row = db.execute(
        text("SELECT user_name FROM newplatform.iam_user WHERE id=:id AND status_cd='VALID'"),
        {'id': actor['userId']},
    ).scalar_one_or_none()
    user_name = str(row or '').strip()
    if not user_name:
        raise SessionError(424, 'HTTP_CALLER_USER_NAME_UNAVAILABLE', '当前执行用户缺少登录账号')
    return user_name


def _resolve_gims_headers(target_origin: str, gims_config: dict[str, str] | None) -> dict[str, str]:
    cfg = gims_config if gims_config is not None else {
        'baseUrl': os.getenv('AGENT_EXTERNAL_API_BASE_URL', ''),
        'ak': os.getenv('AGENT_EXTERNAL_API_AK', os.getenv('EXTERNAL_API_AK', '')),
        'sk': os.getenv('AGENT_EXTERNAL_API_SK', os.getenv('EXTERNAL_API_SK', '')),
    }
    base_url = str(cfg.get('baseUrl') or '').strip()
    ak = str(cfg.get('ak') or '').strip()
    sk = str(cfg.get('sk') or '').strip()
    if not base_url or not ak or not sk:
        raise SessionError(424, 'HTTP_CREDENTIALS_MISSING', 'GIMS 签名凭证尚未配置')
    expected_origin = normalize_origin(base_url)
    if expected_origin != target_origin:
        raise SessionError(422, 'HTTP_GIMS_TARGET_INVALID', 'GIMS 请求地址的协议、域名和端口须与部署配置一致')
    timestamp = str(time_ns() // 1_000_000)
    signature = md5((ak + sk + timestamp).encode('utf-8')).hexdigest()
    return {'ak': ak, 'timestamp': timestamp, 'signature': signature}


def _resolve_auth_headers(
    db,
    actor: dict[str, Any],
    resource_id: str,
    config: dict[str, Any],
    plan: PreparedHttpRequest,
    *,
    cipher: CredentialCipher,
    gims_config: dict[str, str] | None,
) -> dict[str, str]:
    require_gims_signing_authority(actor, config)
    mode = http_request_auth_mode(config)
    if mode == 'GIMS':
        return _resolve_gims_headers(plan.origin, gims_config)
    if mode == 'HEADERS':
        name = _credential_binding_name(resource_id, config)
        stored = _load_credential_row(db, name)
        if stored is None:
            raise SessionError(424, 'HTTP_CREDENTIALS_MISSING', '当前地址未配置 HTTP 请求凭证')
        decrypted = cipher.decrypt('HTTP_REQUEST:' + name, stored)
        try:
            parsed = json.loads(decrypted)
        except ValueError:
            raise SessionError(500, 'HTTP_CREDENTIALS_INVALID', 'HTTP 请求凭证格式无效') from None
        if not isinstance(parsed, dict) or not all(isinstance(k, str) and isinstance(v, str) for k, v in parsed.items()):
            raise SessionError(500, 'HTTP_CREDENTIALS_INVALID', 'HTTP 请求凭证格式无效')
        return parsed
    return {}


def _build_outgoing_headers(
    db,
    actor: dict[str, Any],
    plan: PreparedHttpRequest,
    secret_headers: dict[str, str],
    *,
    preview: bool,
) -> dict[str, str]:
    headers = dict(plan.headers)
    for name, value in secret_headers.items():
        headers[name] = '[REDACTED]' if preview else value
    # 无论静态配置还是凭证，出站前统一以执行主体替换 x-agentPlatform-user（忽略大小写）
    for key in [k for k in headers if k.lower() == CALLER_HEADER.lower()]:
        del headers[key]
    is_api_key = bool(actor.get('apiKeyId')) or str(actor.get('userId') or '').startswith('api-key:')
    if not is_api_key:
        headers[CALLER_HEADER] = _resolve_caller_user_name(db, actor)
    return headers


def _is_successful_status(config: dict[str, Any], status_code: int) -> bool:
    codes = config.get('successStatusCodes')
    if isinstance(codes, list) and codes:
        return any(_is_strict_int(code) and int(code) == status_code for code in codes)
    return 200 <= status_code < 300


def _scrub_text(text_value: str, secrets_list: list[str]) -> str:
    result = text_value
    for secret in secrets_list:
        if secret:
            result = result.replace(secret, '[REDACTED]')
    return result


def _scrub_value(value: Any, secrets_list: list[str]) -> Any:
    if not secrets_list or value is None:
        return value
    if isinstance(value, str):
        return _scrub_text(value, secrets_list)
    if isinstance(value, dict):
        return {_scrub_text(str(k), secrets_list): _scrub_value(v, secrets_list) for k, v in value.items()}
    if isinstance(value, list):
        return [_scrub_value(item, secrets_list) for item in value]
    return '[REDACTED]' if str(value) in secrets_list else value


def _strict_json_loads(raw_bytes: bytes) -> Any:
    """严格解析单个 JSON 值，拒绝尾随非空白字符（对齐 FAIL_ON_TRAILING_TOKENS）。"""
    try:
        decoded_text = raw_bytes.decode('utf-8')
        decoder = json.JSONDecoder()
        stripped = decoded_text.lstrip()
        if not stripped:
            raise ValueError('空响应')
        value, end = decoder.raw_decode(stripped)
        if stripped[end:].strip():
            raise ValueError('存在多余尾随内容')
        return value
    except Exception:
        raise SessionError(502, 'HTTP_RESPONSE_INVALID', '上游返回的 JSON 无效') from None


def _decode_response(
    config: dict[str, Any],
    status_code: int,
    raw_bytes: bytes,
    secret_values: list[str],
) -> dict[str, Any]:
    redact: list[str] = []
    for val in secret_values:
        if val:
            redact.append(val)
            if val.lower().startswith('bearer '):
                stripped = val[7:].strip()
                if stripped:
                    redact.append(stripped)

    output_mapping = _as_dict(config, 'outputMapping')
    condition = _as_dict(config, 'successCondition')
    response_type = http_request_response_type(config)
    result: dict[str, Any] = {}

    if response_type == 'TEXT':
        result['data'] = _scrub_text(raw_bytes.decode('utf-8', errors='replace'), redact)
    elif response_type == 'JSON' and (status_code != 204 or condition or output_mapping):
        raw_value = _strict_json_loads(raw_bytes)
        if condition:
            found, actual = resolve_json_pointer(raw_value, condition['pointer'])
            if not found or not json_equals(actual, condition['equals']):
                raise SessionError(502, 'HTTP_BUSINESS_REJECTED', '上游响应不符合配置的业务成功条件')
        if not output_mapping:
            result['data'] = _scrub_value(raw_value, redact)
        else:
            for field_name, pointer_expr in output_mapping.items():
                found, extracted = resolve_json_pointer(raw_value, pointer_expr)
                if found:
                    result[field_name] = _scrub_value(extracted, redact)

    output_schema = config.get('outputSchema')
    if isinstance(output_schema, dict) and output_schema:
        validate_schema(output_schema, output=True)
        validator = _compile_validator(output_schema)
        if not validator.is_valid(result):
            raise SessionError(502, 'HTTP_RESPONSE_INVALID', '上游结果不符合已发布的输出 Schema')

    return result


def _load_target_resource(
    db,
    actor: dict[str, Any],
    resource_id: str,
    *,
    diagnostic: bool,
    published_version: int | None = None,
) -> dict[str, Any]:
    """按权限加载目标 HTTP_REQUEST 资源的草稿或发布快照。"""
    from service.model_resources import require

    row = directory_row(db, resource_id)
    if row is None:
        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    require(db, row, actor, resource_id, 'EDIT' if diagnostic else 'USE')
    if row['resource_type'] != 'HTTP_REQUEST':
        raise SessionError(422, 'HTTP_REQUEST_TYPE_REQUIRED', '请选择 HTTP 请求能力')
    if row.get('lifecycle_status') == 'DISABLED':
        raise SessionError(409, 'RESOURCE_DISABLED', '绑定资源已停用')

    if diagnostic:
        revision_id = row['draft_id']
        snap = load_http_request_revision(db, revision_id)
        if snap is None:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        snap['publishedVersion'] = row.get('published_version') or 0
        return snap

    current_pub = row.get('published_version') or 0
    if current_pub < 1:
        raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '绑定资源尚未发布')
    target_version = published_version if published_version is not None else current_pub
    revision_id = f'{resource_id}:{target_version}'
    snap = load_http_request_revision(db, revision_id)
    if snap is None:
        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    snap['publishedVersion'] = target_version
    return snap


def _require_allowed_origin(origin_value: str, allowed: frozenset[str]) -> None:
    if origin_value not in allowed:
        raise SessionError(403, 'HTTP_ORIGIN_DENIED', 'HTTP 请求服务地址未在部署配置中登记')


def _send_http(
    trace_id: str,
    request_id: str,
    plan: PreparedHttpRequest,
    outgoing_headers: dict[str, str],
    config: dict[str, Any],
    *,
    http_transport=None,
) -> tuple[int, bytes]:
    """执行受控 HTTP 请求：禁止重定向、禁止自动重试、单次超时 1-60s、响应体上限 1 MiB。"""
    headers = {**outgoing_headers, 'X-Trace-Id': trace_id, 'X-Request-Id': request_id}
    if plan.content_type:
        headers['Content-Type'] = plan.content_type
    content = plan.body.encode('utf-8') if plan.content_type else None
    timeout = httpx.Timeout(float(plan.timeout_seconds), connect=min(10.0, float(plan.timeout_seconds)))
    client_kwargs: dict[str, Any] = {
        'follow_redirects': False,
        'trust_env': False,
        'timeout': timeout,
    }
    if http_transport is not None:
        client_kwargs['transport'] = http_transport
    try:
        with httpx.Client(**client_kwargs) as client:
            with client.stream(plan.method, plan.url, headers=headers, content=content) as response:
                status_code = response.status_code
                if not _is_successful_status(config, status_code):
                    return status_code, b''
                buf = bytearray()
                for chunk in response.iter_bytes():
                    buf.extend(chunk)
                    if len(buf) > MAX_RESPONSE_BYTES:
                        raise SessionError(502, 'HTTP_RESPONSE_TOO_LARGE', 'HTTP 请求响应超过 1 MiB')
                return status_code, bytes(buf)
    except SessionError:
        raise
    except httpx.TimeoutException:
        raise SessionError(504, 'HTTP_TIMEOUT', 'HTTP 请求超时') from None
    except httpx.HTTPError:
        raise SessionError(502, 'HTTP_CONNECTION_FAILED', 'HTTP 请求连接失败') from None


# ---------------------------------------------------------------------------
# 对外业务服务入口（供 controller/http_requests.py 与 capabilities.py 调用）
# ---------------------------------------------------------------------------


def get_http_request_contract(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    published_version: int | None = None,
) -> dict[str, Any]:
    """返回已发布 HTTP_REQUEST 的安全契约（仅暴露 inputSchema / outputSchema）。"""
    _require_human(actor)
    if published_version is not None and (not _is_strict_int(published_version) or int(published_version) < 1):
        raise _invalid('发布版本必须为正整数')
    version_num = int(published_version) if published_version is not None else None
    with engine.connect() as db:
        resource = _load_target_resource(
            db, actor, resource_id, diagnostic=False, published_version=version_num
        )
    config = resource['config']
    return {
        'resourceId': resource_id,
        'publishedVersion': resource['publishedVersion'],
        'inputSchema': http_request_input_schema(config),
        'outputSchema': _as_dict(config, 'outputSchema'),
    }


def save_http_request_credentials(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    headers: Any,
    *,
    allowed_origins=None,
    encryption_key: str | None = None,
    trace_id: str | None = None,
) -> dict[str, bool]:
    """加密保存独立 HTTP_REQUEST 凭证请求头，绑定资源 ID + 规范化源 + 路径模板。"""
    _require_human(actor)
    if not isinstance(headers, dict):
        raise _invalid('headers 必须为对象')
    secure = parse_headers(headers, confidential=True)
    if not secure or len(secure) > 16 or any(not val.strip() for val in secure.values()):
        raise _invalid('请填写 1 至 16 个非空凭证请求头')

    allowed = parse_allowed_origins(allowed_origins)
    cipher = CredentialCipher(encryption_key)
    with engine.begin() as db:
        resource = _load_target_resource(db, actor, resource_id, diagnostic=True)
        config = resource['config']
        if http_request_auth_mode(config) != 'HEADERS':
            raise _invalid('请先保存使用凭证请求头的草稿')
        uri = parse_template_uri(_text(config, 'url', ''))
        _require_allowed_origin(normalize_origin(uri), allowed)
        name = _credential_binding_name(resource_id, config)
        encrypted = cipher.encrypt('HTTP_REQUEST:' + name, json.dumps(secure, ensure_ascii=False))
        _upsert_credential_row(db, name, encrypted)

    LOG.info(
        'http_request_credentials_saved resourceId=%s traceId=%s',
        resource_id,
        trace_id or actor.get('requestId') or '',
    )
    return {'configured': True}


def preview_http_request(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    arguments: Any,
    *,
    allowed_origins=None,
    encryption_key: str | None = None,
    gims_config: dict[str, str] | None = None,
) -> dict[str, Any]:
    """预览已保存草稿构造出的 HTTP 请求（不发送业务请求，凭证头脱敏为 [REDACTED]）。"""
    _require_human(actor)
    allowed = parse_allowed_origins(allowed_origins)
    cipher = CredentialCipher(encryption_key)
    with engine.connect() as db:
        resource = _load_target_resource(db, actor, resource_id, diagnostic=True)
        config = resource['config']
        validate_http_request_config(config)
        plan = prepare_http_request(config, arguments)
        _require_allowed_origin(plan.origin, allowed)
        secret_headers = _resolve_auth_headers(
            db, actor, resource_id, config, plan, cipher=cipher, gims_config=gims_config
        )
        headers = _build_outgoing_headers(db, actor, plan, secret_headers, preview=True)
    if plan.content_type:
        headers['content-type'] = plan.content_type
    return {
        'method': plan.method,
        'url': plan.url,
        'headers': headers,
        'bodyEncoding': http_request_body_encoding(config),
    }


def execute_http_request(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    arguments: Any,
    *,
    source: str = 'direct',
    allowed_origins=None,
    encryption_key: str | None = None,
    gims_config: dict[str, str] | None = None,
    http_transport=None,
    trace_id: str | None = None,
) -> dict[str, Any]:
    """统一执行只读 HTTP_REQUEST 能力（test 使用草稿并完整校验，direct/tool 使用已发布快照）。"""
    diagnostic = source == 'test'
    if source in ('test', 'direct'):
        _require_human(actor)

    start = perf_counter()
    request_id = str(uuid4())
    run_trace = trace_id or str(uuid4())
    method = ''
    status_code = 0
    version = 0
    allowed = parse_allowed_origins(allowed_origins)
    cipher = CredentialCipher(encryption_key)

    try:
        with engine.connect() as db:
            resource = _load_target_resource(db, actor, resource_id, diagnostic=diagnostic)
            version = int(resource.get('publishedVersion') or 0)
            config = resource['config']
            method = http_request_method(config)
            if diagnostic:
                validate_http_request_config(config)
            plan = prepare_http_request(config, arguments)
            _require_allowed_origin(plan.origin, allowed)
            secret_headers = _resolve_auth_headers(
                db, actor, resource_id, config, plan, cipher=cipher, gims_config=gims_config
            )
            outgoing_headers = _build_outgoing_headers(db, actor, plan, secret_headers, preview=False)

        status_code, body_bytes = _send_http(
            run_trace, request_id, plan, outgoing_headers, config, http_transport=http_transport
        )
        if not _is_successful_status(config, status_code):
            raise SessionError(502, 'HTTP_UPSTREAM_STATUS', f'上游 HTTP 状态 {status_code}')

        secret_values = list(secret_headers.values())
        for key, val in outgoing_headers.items():
            if key.lower() == 'authorization':
                secret_values.append(val)
        result = _decode_response(config, status_code, body_bytes, secret_values)
        elapsed_ms = int((perf_counter() - start) * 1000)
        LOG.info(
            'http_request_succeeded source=%s resourceId=%s version=%s method=%s status=%s elapsedMs=%s traceId=%s requestId=%s',
            source, resource_id, version, method, status_code, elapsed_ms, run_trace, request_id,
        )
        return {
            'statusCode': status_code,
            'elapsedMs': elapsed_ms,
            'method': method,
            'result': result,
            'traceId': run_trace,
        }
    except Exception as exc:
        code = exc.code if isinstance(exc, SessionError) else 'HTTP_REQUEST_FAILED'
        elapsed_ms = int((perf_counter() - start) * 1000)
        LOG.warning(
            'http_request_failed source=%s resourceId=%s version=%s method=%s status=%s elapsedMs=%s code=%s traceId=%s requestId=%s',
            source, resource_id, version, method, status_code, elapsed_ms, code, run_trace, request_id,
        )
        raise


def test_http_request(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    arguments: Any,
    *,
    allowed_origins=None,
    encryption_key: str | None = None,
    gims_config: dict[str, str] | None = None,
    http_transport=None,
    trace_id: str | None = None,
) -> dict[str, Any]:
    """维护者试跑已保存草稿。"""
    return execute_http_request(
        engine,
        actor,
        resource_id,
        arguments,
        source='test',
        allowed_origins=allowed_origins,
        encryption_key=encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
        trace_id=trace_id,
    )


def invoke_http_request(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    arguments: Any,
    *,
    source: str = 'direct',
    allowed_origins=None,
    encryption_key: str | None = None,
    gims_config: dict[str, str] | None = None,
    http_transport=None,
    trace_id: str | None = None,
) -> dict[str, Any]:
    """调用已发布 HTTP_REQUEST 版本。"""
    return execute_http_request(
        engine,
        actor,
        resource_id,
        arguments,
        source=source,
        allowed_origins=allowed_origins,
        encryption_key=encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
        trace_id=trace_id,
    )
