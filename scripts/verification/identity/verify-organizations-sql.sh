#!/usr/bin/env bash
# 仅在全新、无网络/端口/业务卷的PG9.2.4容器实跑当前XML的BoundSql。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
export JAVA_HOME="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
output="${NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR:-$root/evidence/organization-picker-20261104/directory}"
mkdir -p "$output"
image="newplatform-pg924:9.2.4"
expected_image="sha256:0454315b8c54c3bc11e76724cfe2a8235516fc5bb0608408af2f780819b52386"
container_id=""
cleanup() {
  if [[ -n "$container_id" ]]; then docker rm --force --volumes "$container_id" > "$output/sql-container-cleanup.log" 2>&1; fi
}
trap cleanup EXIT
docker_endpoint="${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}"
if [[ "$docker_endpoint" != "unix://$HOME/.docker/run/docker.sock" ]]; then
  printf '%s\n' 'SQL探针仅获准使用本机Docker Desktop unix socket。' >&2
  exit 2
fi
# 先确保当前组织源码已编译；复用目录专属产物，不连接任何既有业务服务。
bash scripts/verification/identity/verify-organizations.sh > "$output/sql-prerequisite.log" 2>&1
actual_image="$(docker image inspect "$image" --format '{{.Id}}')"
if [[ "$actual_image" != "$expected_image" ]]; then
  printf '%s\n' '临时SQL验证镜像与已授权摘要不符。' >&2
  exit 2
fi
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
"$JAVA_HOME/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.OrganizationDirectoryProbe --emit-sql "$output/generated-organizations.sql"
container_name="organization-directory-20261104-$$"
probe_password="$(/usr/bin/uuidgen)"
container_id="$(docker run --detach --network none --name "$container_name" --label codex.task=organization-picker-20261104-directory --env POSTGRES_PASSWORD="$probe_password" "$expected_image")"
printf '%s\n' "$container_id" > "$output/sql-container-id.txt"
ready=false
for attempt in $(seq 1 30); do
  if docker exec --env PGPASSWORD="$probe_password" "$container_id" psql -U postgres -d postgres -Atqc 'SELECT 1' > "$output/sql-ready.log" 2>&1; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  docker logs "$container_id" > "$output/sql-container.log" 2>&1
  printf '%s\n' '任务自身临时PG9.2.4容器未就绪。' >&2
  exit 1
fi
docker inspect "$container_id" --format '{{json .HostConfig.NetworkMode}} {{json .HostConfig.PortBindings}} {{json .Mounts}}' > "$output/sql-isolation.log"
docker exec -i --env PGPASSWORD="$probe_password" "$container_id" psql -X -q -A -t -v ON_ERROR_STOP=1 -U postgres -d postgres \
  < "$output/generated-organizations.sql" > "$output/sql-results.log" 2>&1
/usr/bin/python3 - "$output" <<'PY' | tee "$output/sql-assertions.log"
import collections, json, pathlib, sys
output = pathlib.Path(sys.argv[1])
cases = collections.defaultdict(list)
version = None
for line in (output / 'sql-results.log').read_text().splitlines():
    if line.startswith('server-version|'):
        version = line.split('|', 1)[1]
    elif '|' in line:
        name, data = line.split('|', 1)
        cases[name].append(json.loads(data))
checks = 0
def verify(condition, message):
    global checks
    checks += 1
    if not condition:
        raise AssertionError(message)
def ids(name): return [row['id'] for row in cases[name]]
def count(name): return cases[name + '-count'][0]['count']
verify(version == '9.2.4', '真实目标须为PostgreSQL9.2.4')
verify(len(cases['roots-first']) == 20 and count('roots-first') == 25, '默认根第一页与总数')
verify(len(cases['roots-second']) == 5 and count('roots-second') == 25, '默认根第二页与总数')
verify(ids('roots-first') + ids('roots-second') == ['root-%02d' % i for i in range(25)], '根分页无重复/遗漏且不重挂失效父的子级')
verify(len(cases['children-first']) == 20 and count('children-first') == 23, '直属第一页及总数')
verify(len(cases['children-second']) == 3 and count('children-second') == 23, '直属第二页及总数')
verify(all(row['parentid'] == 'root-00' for row in cases['children-first'] + cases['children-second']), '直属查询不混入非直属')
verify(ids('grandchildren') == ['grandchild'] and count('grandchildren') == 1, '孙节点必须单独进入直属层')
verify(cases['leaf'] == [] and count('leaf') == 0, '叶节点空页与总数')
leaf = cases['grandchildren'][0]
verify(leaf['haschildren'] is False, '真实叶标记不信任isLeaf=0')
verify(cases['roots-first'][0]['haschildren'] is True, '真实非叶标记不信任isLeaf=1')
verify(cases['roots-second'][-1]['haschildren'] is False, '无子级根的hasChildren为false')
expected = [{'id': 'root-00', 'name': '根0'}, {'id': 'child-00', 'name': '同名'}, {'id': 'grandchild', 'name': '同名'}]
verify(json.loads(leaf['pathjson']) == expected, 'PG9.2路径JSON为真实根到自身且只有id/name')
verify(json.loads(cases['roots-first'][0]['pathjson']) == expected[:1], '根路径包含自身')
verify(len(cases['search-first']) == 5 and len(cases['search-second']) == 5 and count('search-first') == 25 and count('search-second') == 25, '全目录文本搜索服务端分页与总数')
verify(set(ids('search-first')).isdisjoint(ids('search-second')), '搜索跨页无重复')
verify(len(cases['search-direct']) == 5 and count('search-direct') == 23 and all(row['parentid'] == 'root-00' for row in cases['search-direct']), '文本加父级仅搜索直属层并分页')
verify(cases['search-literal'] == [] and count('search-literal') == 0, '文本百分号下划线按字面匹配')
verify(ids('lookup') == ['child-00', 'grandchild', 'orphan'], 'lookup排除缺席/停用/未同步/墓碑/不存在ID')
verify(json.loads(cases['lookup'][1]['pathjson']) == expected and cases['lookup'][1]['haschildren'] is False, 'lookup包含真实路径与叶标记')
verify(cases['lookup'][-1]['parentid'] == 'inactive-root' and json.loads(cases['lookup'][-1]['pathjson']) == [{'id': 'inactive-root', 'name': '失效父'}, {'id': 'orphan', 'name': '孤立的有效子'}], '停用父仍是实际路径且不重挂')
verify(cases['lookup-empty'] == [], '空ID列表不全量回退')
verify(cases['lookup-injection'] == [], '绑定恶意ID不产生SQL注入')
verify(len(cases['roots-default13-first']) == 13 and len(cases['roots-default13-second']) == 12, '默认13条的SQL分页')
verify(count('roots-default13-first') == 25 and ids('roots-default13-first') + ids('roots-default13-second') == ids('roots-first') + ids('roots-second'), '13和显式20分页目录相同')
verify(ids('subtree-root-00') == ['child-%02d' % i for i in range(23)] + ['grandchild', 'root-00'], '一次SQL仅取有效父子孙并阻断失效链')
for invalid in ['missing', 'disabled', 'absent', 'unsynced', 'deleted', 'inactive-root']:
    verify(cases['subtree-' + invalid] == [], '失效或不存在起点不扩展子树: ' + invalid)
verify(ids('subtree-cycle-a') == ['cycle-a', 'cycle-b'], 'UNION对子树环去重并终止')
expected_people = ['person-child', 'person-disabled', 'person-grand', 'person-multi', 'person-root']
actual_people = ids('people-root-first') + ids('people-root-second') + ids('people-root-third')
verify(actual_people == expected_people, '本地父公司人员跨页覆盖本级子孙且无重复')
verify([count(name) for name in ['people-root-first', 'people-root-second', 'people-root-third']] == [5, 5, 5], '人员三页count一致')
verify([len(cases[name]) for name in ['people-root-first', 'people-root-second', 'people-root-third']] == [2, 2, 1], '人员数据库分页2/2/1')
verify(all('blocked' not in person and person != 'person-other' for person in actual_people), '无关公司与失效链人员不混入')
verify(ids('people-enabled') == ['person-child', 'person-grand', 'person-multi', 'person-root'] and count('people-enabled') == 4, '启用筛选与子树同时生效')
verify(ids('people-disabled') == ['person-disabled'] and count('people-disabled') == 1, '原停用筛选不被组织子树改变')
verify(ids('people-search-first') + ids('people-search-second') == ['person-grand', 'person-multi', 'person-root'] and count('people-search-first') == count('people-search-second') == 3, '搜索启用条件分页与count一致')
verify(ids('people-child') == ['person-child', 'person-disabled', 'person-grand', 'person-multi'] and count('people-child') == 4, '子部门包含孙级并将多关系人员去重')
verify(ids('people-grand') == ['person-grand', 'person-multi'] and count('people-grand') == 2, '叶部门仅自身人员')
verify(ids('people-other') == ['person-other'] and count('people-other') == 1, '其他公司独立查询')
verify(ids('people-self-role') == ['person-multi', 'person-root'] and count('people-self-role') == 2, '角色筛选SELF仍仅直接组织成员')
for name in ['people-missing', 'people-invalid']:
    verify(cases[name] == [] and count(name) == 0, '无有效范围不回退全员: ' + name)
verify(ids('people-cycle') == ['person-cycle'] and count('people-cycle') == 1, '环目录人员不重复且查询终止')
people = {row['id']: row for name in ['people-root-first', 'people-root-second', 'people-root-third'] for row in cases[name]}
verify(set(json.loads(people['person-root']['rolesjson'])) == {'ROOT_SELF', 'ROOT_SUBTREE'}, '父级人员保留SELF与SUBTREE角色')
verify(set(json.loads(people['person-child']['rolesjson'])) == {'ROOT_SUBTREE'} and set(json.loads(people['person-grand']['rolesjson'])) == {'ROOT_SUBTREE'}, '子孙人员不因查询范围扩大继承SELF')
verify(len(json.loads(people['person-multi']['orgidsjson'])) == 3 and actual_people.count('person-multi') == 1, '多组织关系不放大结果与总数')
print('ORGANIZATION_SQL_PASSED checks=%d database=PostgreSQL-%s mapper=ACTUAL_BOUND_SQL target=TASK_EPHEMERAL_CONTAINER' % (checks, version))
PY
