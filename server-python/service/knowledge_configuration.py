from urllib.parse import urlsplit

from service.local_session import SessionError


POLICY_FIELDS = ('policyType', 'policyResourceId', 'projectId')


def require_plain_knowledge(config):
    if any(str(config.get(key) or '').strip() for key in POLICY_FIELDS):
        raise SessionError(503, 'KNOWLEDGE_POLICY_UNAVAILABLE', '知识库策略服务不可用')


def validate_knowledge_config(config, *, allow_policy=False):
    # 标准启动已装配投资项目授权器时，由调用方先完成策略与项目归属校验，这里放行策略字段
    if not allow_policy:
        require_plain_knowledge(config)

    def invalid(message):
        raise SessionError(400, 'VALIDATION_FAILED', message)

    def integer(key, fallback):
        value = config.get(key)
        if value is None:
            return fallback
        if not isinstance(value, (int, float)) or isinstance(value, bool):
            invalid(key + '须为整数数字')
        if abs(value) > 2147483648 or int(value) != value:
            invalid(key + '须为整数且不超过允许范围')
        return int(value)

    def field(key, fallback=''):
        value = config.get(key)
        if value is None:
            return fallback
        if not isinstance(value, str):
            invalid(key + ' 必须为字符串')
        return value.strip() or fallback

    strategy = config.get('chunkStrategy')
    if strategy is not None and not isinstance(strategy, str):
        invalid('切片策略须为字符串')
    strategy = (strategy or '').strip() or 'GENERAL'
    if strategy not in ('GENERAL', 'RECURSIVE', 'HEADING', 'PARENT_CHILD'):
        invalid('不支持的切片策略，仅支持GENERAL、RECURSIVE、HEADING、PARENT_CHILD')
    size = integer('chunkSize', 1000)
    overlap = integer('chunkOverlap', 150)
    parent = integer('parentChunkSize', 4000)
    if not 64 <= size <= 16000 or not 0 <= overlap <= 15999 or strategy != 'HEADING' and overlap >= size:
        invalid('切片大小须在64至16000间，重叠须为非负整数且小于切片大小')
    if not 64 <= parent <= 16000:
        invalid('父块长度须为64至16000间的整数')
    if strategy == 'PARENT_CHILD' and parent <= size:
        invalid('父块长度必须大于子块长度')
    mode = field('vectorMode', 'DEFAULT')
    if mode not in ('DEFAULT', 'CUSTOM'):
        invalid('向量连接模式必须为 DEFAULT 或 CUSTOM')
    kind = field('vectorType', 'QDRANT')
    if kind not in ('QDRANT', 'MILVUS', 'WEAVIATE', 'PGVECTOR', 'ELASTICSEARCH'):
        invalid('向量库类型必须为 QDRANT、MILVUS、WEAVIATE、PGVECTOR 或 ELASTICSEARCH')
    endpoint = field('vectorUrl')
    if mode == 'CUSTOM' and not endpoint:
        invalid('自定义向量连接必须填写服务地址')
    if endpoint:
        try:
            uri = urlsplit(endpoint.removeprefix('jdbc:') if kind == 'PGVECTOR' else endpoint)
            valid = (uri.scheme in (('postgresql',) if kind == 'PGVECTOR' else ('http', 'https'))
                     and uri.hostname and uri.username is None and not uri.fragment)
        except ValueError:
            valid = False
        if not valid:
            invalid('向量服务地址无效或包含凭证')
    reference = field('vectorCredentialRef')
    if reference and not endpoint:
        invalid('保存自定义密钥前必须填写对应向量服务地址')
    if reference:
        # 延迟导入避免与 service.vector_credentials -> service.model_resources 产生顶层循环依赖
        from service.vector_credentials import validate_vector_config
        validate_vector_config(config)
    elif mode == 'CUSTOM' and kind == 'PGVECTOR':
        invalid('PostgreSQL 连接请先保存数据库用户名和密码')
    integer('ocrMaxPages', 0)
