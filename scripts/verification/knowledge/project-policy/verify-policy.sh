#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"

/usr/bin/python3 - <<'PY'
from pathlib import Path

root = Path.cwd()
def read(path):
    return (root / path).read_text(encoding="utf-8")

policy = read("server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgePolicy.java")
resource = read("server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceService.java")
runtime = read("server/src/main/java/com/shenzhenenergy/newplatform/runtime/AgentExecution.java")
run = read("server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunService.java")
scope = read("server/src/main/java/com/shenzhenenergy/newplatform/identity/ExecutionScope.java")
authorization = read("server/src/main/java/com/shenzhenenergy/newplatform/identity/KnowledgeAuthorization.java")
client = read("server/src/main/java/com/shenzhenenergy/newplatform/knowledge/InvestmentProjectAuthorizationClient.java")
gims = read("server/src/main/java/com/shenzhenenergy/newplatform/integration/gims/AgentExternalApiClient.java")
permission_dto = read("server/src/main/java/com/shenzhenenergy/newplatform/integration/gims/common/investment/GetPermissionLogicResponse.java")
project_dto = read("server/src/main/java/com/shenzhenenergy/newplatform/integration/gims/common/investment/GetProjectCodeAndNameResponse.java")
application = read("server/src/main/resources/application.yml")
mapper = read("server/src/main/resources/mapper/assets/KnowledgeBaseDefinitionMapper.xml")
ddl = read("db/011_knowledge_project_policy.sql")

checks = {
    "fixed policy codes": "PLATFORM_ONLY" in policy and "INVESTMENT_PROJECT_V1" in policy,
    "policy resource gate": "requireKnowledgePolicyResource" in resource and "RESOURCE_NOT_PUBLISHED" in resource and 'access.require(actor,id,"USE")' in resource,
    "policy resource admin lifecycle": "POLICY_RESOURCE_ADMIN_ONLY" in resource and "requireKnowledgePolicyAdministrator(actor,old.data())" in resource and "requireKnowledgePolicyAdministrator(actor,r.data())" in resource,
    "policy resource cannot be generic dependency": "知识策略资源只能通过知识库策略字段绑定" in resource,
    "policy resource identity immutable": "知识策略资源类型和策略代码创建后不能变更" in resource,
    "immutable project binding": '知识库创建后不能变更策略或项目归属' in resource,
    "typed run authorization": "KnowledgeAuthorization" in scope and "knowledgeAuthorization" in run and "allowedProjectIds" in authorization,
    "single knowledge tool": 'return "search_knowledge"' in runtime and 'PARAMETERS=Set.of("query","topK")' in runtime and "new KnowledgeSearchTool(scope)" in runtime,
    "no per-knowledge model tool": 'if("KNOWLEDGE".equals(resourceType)) knowledgeBound=true;' in runtime and 'if("GRAPH".equals(resourceType)) toolkit.registerAgentTool(new RetrievalTool' in runtime,
    "central gims client": all(name in gims for name in ("getPermissionLogic", "getProjectCodeAll", "getAttachmentCollection", "getLoadDocData", "downloadAttachment", "getOverseasProjectFundsNew")) and 'agent.external-api.ak' in gims and 'agent.external-api.sk' in gims and 'header(SIGNATURE_HEADER' in gims and 'getInstance("MD5")' in gims,
    "copied gims dto contracts": "class GetPermissionLogicResponse" in permission_dto and "class GetProjectCodeAndNameResponse" in project_dto,
    "knowledge adapter delegates gims": "AgentExternalApiClient" in client and "gims.getPermissionLogic" in client and "gims.getProjectCodeAll" in client and "WebClient" not in client,
    "gims configuration": all(name in application for name in ("external-api:", "base-url", "enum-item", "project-code-type", "EXTERNAL_API_AK", "EXTERNAL_API_SK")),
    "index authorization gate": "requireKnowledgeAuthorization(scope, config)" in read("server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeService.java"),
    "typed persistence columns": all(x in mapper for x in ("policy_resource_id", "policy_type", "project_id")),
    "postgres checks": "knowledge_policy_type_check" in ddl and "knowledge_policy_project_check" in ddl and "knowledge_policy_resource_check" in ddl and "policy_resource_id IS NOT NULL" in ddl,
}
failed = [name for name, ok in checks.items() if not ok]
for name, ok in checks.items():
    print(f"{'PASS' if ok else 'FAIL'} {name}")
if failed:
    raise SystemExit("project policy static verification failed: " + ", ".join(failed))
print(f"KNOWLEDGE_PROJECT_POLICY_STATIC_PASSED checks={len(checks)}")
PY
