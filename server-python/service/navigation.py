GROUPS = (
    ('workspace', '工作空间', (
        ('workbench', '默认聊天', 'MessageSquareText'), ('agents', '智能体', 'Bot'),
        ('files', '文件与成果', 'FolderOpen'),
    )),
    ('build', '建设与协作', (
        ('resources', '资源与应用', 'Boxes'), ('models', '模型供应商', 'Cpu'),
        ('knowledge', '知识中心', 'Library'), ('graphs', '知识图谱', 'Network'),
        ('workflows', '工作流', 'Workflow'), ('schedules', '自动化任务', 'CalendarClock'),
    )),
    ('management', '管理与服务', (
        ('resource-bundles', '资源包与分配', 'PackageOpen'), ('roles', '角色管理', 'ShieldCheck'),
        ('organization', '组织与授权', 'Building2'), ('api-keys', '开放 API Key', 'KeyRound'),
        ('api-key-audits', '开放调用审计', 'ScrollText'), ('operations', '运行与治理', 'Activity'),
        ('personal', '个人中心', 'UserRound'), ('auth-integrations', '认证接入管理', 'ShieldCheck'),
    )),
)


RESOURCE_MENU = {
    'AGENT': 'agents', 'MODEL': 'models', 'KNOWLEDGE': 'knowledge',
    'GRAPH': 'graphs', 'WORKFLOW': 'workflows',
}
CREATOR_MENUS = {'resources', *RESOURCE_MENU.values()}


def navigation_for(actor, effective_menu_ids=(), owned_resource_types=()):
    api_key = actor['userId'].startswith('api-key:')
    admin = actor['platformAdmin'] and not api_key
    catalog = [
        {'id': item, 'to': '/' + item, 'label': label, 'icon': icon,
         'groupId': group_id, 'groupLabel': group_label}
        for group_id, group_label, items in GROUPS for item, label, icon in items
        if item != 'auth-integrations' or admin
    ]
    if api_key:
        allowed = set()
    elif admin:
        allowed = {item['id'] for item in catalog}
    else:
        allowed = set(effective_menu_ids)
        allowed.add('knowledge')
        allowed.update(RESOURCE_MENU.get(kind, 'resources') for kind in owned_resource_types)
        if 'RESOURCE_CREATE' in actor['capabilities']:
            allowed.update(CREATOR_MENUS)
    return {'catalog': catalog, 'menuIds': [item['id'] for item in catalog if item['id'] in allowed]}
