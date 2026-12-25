#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="${OPERATIONS_AUDIT_HTTP_EVIDENCE_DIR:-$root/evidence/operations-audit-http-$(date -u +%Y%m%dT%H%M%SZ)}"
image="${OPERATIONS_AUDIT_POSTGRES_IMAGE:-postgres:9.2}"
jar="$root/server/target/newplatform-server-1.0.0.jar"
mkdir -p "$out"
chmod 700 "$out"
printf 'cwd=%s\ncommand=bash scripts/verification/operations/verify-audit-http-isolated.sh\n' "$root" > "$out/run.txt"
docker image inspect "$image" > "$out/image.json"
test -f "$jar"
shasum -a 256 "$jar" > "$out/jar.sha256"

container_id=''
app_pid=''
cleanup() {
  if [[ -n "$app_pid" ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
  fi
  if [[ -n "$container_id" ]]; then
    docker logs "$container_id" > "$out/postgres.log" 2>&1 || true
    docker rm --force --volumes "$container_id" > "$out/container-cleanup.log" 2>&1 || true
  fi
}
trap cleanup EXIT

password="audit-probe-$(openssl rand -hex 20)"
container_name="operations-audit-http-$$"
container_id="$(docker run --detach --name "$container_name" --network bridge --publish 127.0.0.1::5432 \
  --label codex.task=operations-audit-http --env POSTGRES_PASSWORD="$password" "$image")"
port="$(docker port "$container_id" 5432/tcp | sed 's/.*://')"
printf 'container=%s\nimage=%s\nhost=127.0.0.1\nport=%s\nnetwork=bridge\nport_binding=127.0.0.1 only\n' \
  "$container_id" "$image" "$port" > "$out/target.txt"

ready=false
for attempt in $(seq 1 60); do
  if docker logs "$container_id" 2>&1 | rg -q 'PostgreSQL init process complete' &&
      docker exec --env PGPASSWORD="$password" "$container_id" psql -X -U postgres -d postgres -Atqc 'SELECT 1' \
        > "$out/database-ready.txt" 2>/dev/null; then
    ready=true
    break
  fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  printf '%s\n' 'Temporary PostgreSQL did not become ready.' >&2
  exit 1
fi
{
  printf 'CREATE SCHEMA newplatform;\n'
  cat "$root/db/newplatform_ddl.sql" "$root/db/newplatform_runtime_dml.sql"
} | docker exec -i --env PGPASSWORD="$password" "$container_id" psql -X -U postgres -d postgres -v ON_ERROR_STOP=1 \
  > "$out/schema.log" 2>&1
docker exec --env PGPASSWORD="$password" "$container_id" psql -X -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -c "INSERT INTO newplatform.iam_org (id,name,org_type,parent_id,enabled,directory_present,synced_at,status_cd,row_version,created_at,updated_at) VALUES ('audit-org-root','Synthetic Root','ORG',NULL,TRUE,TRUE,CURRENT_TIMESTAMP,'VALID',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),('audit-org-child','Synthetic Child','ORG','audit-org-root',TRUE,TRUE,CURRENT_TIMESTAMP,'VALID',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);" \
  > "$out/identity-fixtures.log" 2>&1

port_app="$(/usr/bin/python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"
mkdir -p "$out/runtime"
cd "$out"
java -jar "$jar" --server.address=127.0.0.1 --server.port="$port_app" \
  --spring.datasource.url="jdbc:postgresql://127.0.0.1:$port/postgres?currentSchema=newplatform" \
  --spring.datasource.username=postgres --spring.datasource.password="$password" \
  --platform.identity-mode=simulated --platform.userhub.base-url= \
  --platform.runtime-directory="$out/runtime" \
  --platform.credentials.encryption-key=synthetic-audit-probe-key-32chars \
  > "$out/application.log" 2>&1 &
app_pid=$!
base_url="http://127.0.0.1:$port_app"
printf 'application_url=%s\napplication_bind=127.0.0.1\n' "$base_url" >> "$out/target.txt"
ready=false
for attempt in $(seq 1 90); do
  if curl -fsS "$base_url/api/health" > "$out/health.json" 2>/dev/null; then
    ready=true
    break
  fi
  if ! kill -0 "$app_pid" 2>/dev/null; then break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  tail -100 "$out/application.log" >&2
  exit 1
fi

OPERATIONS_AUDIT_HTTP_BASE_URL="$base_url" \
OPERATIONS_AUDIT_HTTP_EVIDENCE_DIR="$out" \
OPERATIONS_AUDIT_HTTP_CONTAINER="$container_id" \
OPERATIONS_AUDIT_HTTP_PASSWORD="$password" \
/usr/bin/python3 - <<'PY'
import concurrent.futures
import http.cookiejar
import json
import os
import pathlib
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request

base = os.environ["OPERATIONS_AUDIT_HTTP_BASE_URL"]
out = pathlib.Path(os.environ["OPERATIONS_AUDIT_HTTP_EVIDENCE_DIR"])
container = os.environ["OPERATIONS_AUDIT_HTTP_CONTAINER"]
pg_password = os.environ["OPERATIONS_AUDIT_HTTP_PASSWORD"]
checks = 0
events = []
started = time.monotonic()
http_log = (out / "http-events.jsonl").open("w", buffering=1)

def check(ok, message):
    global checks
    checks += 1
    if not ok:
        raise AssertionError(message)

jar = http.cookiejar.CookieJar()
client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))

def request(method, path, body=None, expected=200, headers=None, opener=client):
    payload = None if body is None else json.dumps(body).encode()
    request_headers = {"Content-Type": "application/json"}
    if headers:
        request_headers.update(headers)
    req = urllib.request.Request(base + path, data=payload, headers=request_headers, method=method)
    try:
        with opener.open(req, timeout=30) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    http_log.write(json.dumps({"method": method, "path": path, "status": status, "expected": expected}) + "\n")
    check(status == expected, f"{method} {path}: expected HTTP {expected}, got {status}: {raw[:500]!r}")
    if raw and "json" in request_headers.get("Accept", "application/json"):
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return raw.decode("utf-8", "replace")
    return raw.decode("utf-8", "replace")

def sql(query):
    env = dict(os.environ, PGPASSWORD=pg_password)
    return subprocess.check_output(["docker", "exec", "--env", "PGPASSWORD=" + pg_password, container,
                                    "psql", "-X", "-U", "postgres", "-d", "postgres", "-Atqc", query],
                                   env=env, text=True).strip()

login = request("POST", "/api/auth/login", {"userName": "star", "password": "staragent"})
check(login.get("platformAdmin") is True, "star fixture must be platform administrator")

created = request("POST", "/api/resources", {
    "type": "GRAPH", "name": "synthetic audit original", "description": "synthetic operation snapshot", "config": {}
})
resource_id = created["id"]
events.append(("RESOURCE_CREATED", resource_id, "synthetic audit original"))
updated = request("PUT", "/api/resources/" + urllib.parse.quote(resource_id, safe=""), {
    "type": "GRAPH", "name": "synthetic audit renamed", "description": "synthetic operation snapshot", "config": {}, "recordVersion": 1
})
check(updated["recordVersion"] == 2, "resource update increments record version")
events.append(("RESOURCE_UPDATED", resource_id, "synthetic audit renamed"))
request("POST", "/api/resources/" + urllib.parse.quote(resource_id, safe="") + "/publish")
events.append(("RESOURCE_PUBLISHED", resource_id, "synthetic audit renamed"))

bundle = request("POST", "/api/resource-bundles", {
    "name": "synthetic audit bundle", "description": "synthetic", "resourceIds": [resource_id], "menuIds": []
})
bundle_id = bundle["id"]
person_grant = request("POST", "/api/resource-bundle-grants", {
    "bundleId": bundle_id, "subjectType": "USER", "subjectId": "star", "actions": ["USE"], "orgScope": "SELF"
})
org_grant = request("POST", "/api/resource-bundle-grants", {
    "bundleId": bundle_id, "subjectType": "ORG", "subjectId": "audit-org-root", "actions": ["USE"], "orgScope": "SELF"
})
batch_grants = request("POST", "/api/resource-bundle-grants/batch", {
    "bundleId": bundle_id, "subjectType": "ORG", "subjectIds": ["audit-org-root", "audit-org-child"],
    "actions": ["USE"], "orgScope": "SUBTREE"
})
check(batch_grants.get("count") == 2, "organization batch grant creates both requested relationships")
for grant in [person_grant, org_grant, *batch_grants["items"]]:
    request("DELETE", "/api/resource-bundle-grants/" + urllib.parse.quote(grant["id"], safe=""))
check(len(sql("SELECT id FROM newplatform.auth_bundle_grant WHERE status_cd='VALID' AND bundle_id='" + bundle_id + "'")) == 0,
      "person, organization, and batch bundle grants were all revoked")

probe_role = request("POST", "/api/roles", {
    "code": "AUDIT_PROBE", "name": "Synthetic Audit Probe", "description": "synthetic", "enabled": True,
    "capabilities": [], "bundles": []
})
probe_role_id = probe_role["id"]
request("POST", "/api/role-assignments", {
    "roleId": probe_role_id, "subjectType": "USER", "subjectId": "star", "orgScope": "SELF"
})

def assign_role(_):
    return request("POST", "/api/role-assignments", {
        "roleId": probe_role_id, "subjectType": "USER", "subjectId": "star", "orgScope": "SELF"
    }, expected=409)

with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
    chain_while_writing = pool.submit(request, "GET", "/api/operations/audit-integrity")
    role_results = list(pool.map(assign_role, range(6)))
    check(chain_while_writing.result()["status"] == "CONSISTENT", "verification and writes share a consistent chain")
check(len(role_results) == 6, "all concurrent duplicate role requests rejected as duplicates")
role_rows = request("GET", "/api/role-assignments?roleId=" + urllib.parse.quote(probe_role_id, safe="") + "&subjectType=USER&subjectId=star")
check(sum(1 for row in role_rows if row.get("subjectId") == "star") == 1,
      "concurrent duplicate role requests leave one effective relationship")
duplicate_assignment = next(row for row in role_rows if row.get("subjectId") == "star")
request("DELETE", "/api/role-assignments/" + urllib.parse.quote(duplicate_assignment["id"], safe=""))
check(not request("GET", "/api/role-assignments?roleId=" + urllib.parse.quote(probe_role_id, safe="") + "&subjectType=USER&subjectId=star"),
      "single synthetic role relationship revoked after duplicate probe")
batch_role = request("POST", "/api/role-assignments/batch", {
    "roleId": "platform-member", "subjectType": "ORG", "subjectIds": ["audit-org-root", "audit-org-child"], "orgScope": "SUBTREE"
})
check(batch_role.get("count") == 2, "organization role batch grant assigns two relationships")
role_orgs = request("GET", "/api/role-assignments?roleId=platform-member&subjectType=ORG")
for row in role_orgs:
    if row.get("subjectId") in {"audit-org-root", "audit-org-child"}:
        request("DELETE", "/api/role-assignments/" + urllib.parse.quote(row["id"], safe=""))
check(not [row for row in request("GET", "/api/role-assignments?roleId=platform-member&subjectType=ORG")
           if row.get("subjectId") in {"audit-org-root", "audit-org-child"}], "batch role relationships were revoked")

request("POST", "/api/resources/" + urllib.parse.quote(resource_id, safe="") + "/disable")
events.append(("RESOURCE_DISABLED", resource_id, "synthetic audit renamed"))
request("DELETE", "/api/resources/" + urllib.parse.quote(resource_id, safe=""))
events.append(("RESOURCE_DELETED", resource_id, "synthetic audit renamed"))

snapshots = []
for action, target_id, target_name in events:
    query = urllib.parse.urlencode({"action": action, "resourceId": target_id, "page": 1, "pageSize": 100})
    page = request("GET", "/api/operations/audit-records?" + query)
    matching = [row for row in page["items"] if row.get("action") == action]
    check(len(matching) == 1, f"one list row for {action}")
    summary = matching[0].get("summary", {})
    check(summary.get("target", {}).get("name") == target_name, f"{action} list summary preserves object name")
    detail = request("GET", "/api/operations/audit-records/" + urllib.parse.quote(matching[0]["id"], safe=""))
    operation = detail.get("operation", {})
    check(operation.get("schemaVersion") == 1, f"{action} detail carries operation schema v1")
    check(operation.get("target", {}).get("name") == target_name, f"{action} detail preserves object name")
    check(bool(detail.get("requestId")), f"{action} detail carries requestId")
    check("apiKeyId" in detail, f"{action} detail carries apiKeyId envelope")
    snapshots.append({"action": action, "auditId": matching[0]["id"], "resourceId": target_id,
                      "targetName": operation.get("target", {}).get("name")})

status_query = urllib.parse.urlencode({"status": "SUCCEEDED", "resourceId": resource_id, "page": 1, "pageSize": 100})
status_page = request("GET", "/api/operations/audit-records?" + status_query)
check(all(row.get("summary", {}).get("outcome") == "SUCCEEDED" for row in status_page["items"]),
      "status=SUCCEEDED filters by operation outcome")
check(any(row.get("action") == "RESOURCE_CREATED" for row in status_page["items"]),
      "status=SUCCEEDED includes the successful resource creation")

csv_query = urllib.parse.urlencode({"resourceId": resource_id, "includeDetails": "true", "status": "SUCCEEDED"})
csv = request("GET", "/api/operations/audit-records.csv?" + csv_query, headers={"Accept": "text/csv"})
check("targetName" in csv.splitlines()[0] and "synthetic audit renamed" in csv,
      "detailed CSV contains object columns and deleted resource snapshot")
check("requestId" in csv.splitlines()[0] and "apiKeyId" in csv.splitlines()[0],
      "detailed CSV contains request and API key correlation columns")

sql("INSERT INTO newplatform.ops_audit_event "
    "(id,actor_ref,resource_ref,module,action_code,occurred_at,details,body_field_mask,created_at,updated_at) VALUES "
    "('audit-legacy-publication','star','" + resource_id + "','RESOURCE','RESOURCE_PUBLISHED',CURRENT_TIMESTAMP,"
    """'{"publishedVersion":1}',2047,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),"""
    "('audit-legacy-grant','star','" + bundle_id + "','RESOURCE','RESOURCE_BUNDLE_GRANTED',CURRENT_TIMESTAMP,"
    """'{"subjectType":"ORG","subjectId":"audit-org-root","orgScope":"SUBTREE","actions":["USE"]}',2047,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
legacy_publication = request("GET", "/api/operations/audit-records/audit-legacy-publication")
legacy_target = legacy_publication["operation"]["target"]
check(legacy_publication["chainStatus"] == "LEGACY_UNVERIFIED"
      and legacy_target["name"] == "synthetic audit renamed" and legacy_target["nameSource"] == "PUBLISHED_VERSION",
      "legacy publication uses the immutable version name and preserves legacy chain status")
legacy_grant = request("GET", "/api/operations/audit-records/audit-legacy-grant")["operation"]
check(not legacy_grant["target"].get("name") and legacy_grant["assignment"]["subject"]["id"] == "audit-org-root"
      and legacy_grant["assignment"]["orgScope"] == "SUBTREE" and legacy_grant["assignment"]["bundles"][0]["actions"] == ["USE"],
      "legacy grants retain known facts without borrowing current bundle or subject names")

# A synthetic authenticated ordinary user can read neither another actor's detail nor CSV rows.
other_token = "synthetic-audit-other-session-token"
other_session = __import__("hashlib").sha256(other_token.encode()).hexdigest()
sql("INSERT INTO newplatform.iam_principal (id,principal_type,created_at,updated_at) "
    "VALUES ('audit-other','USER',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP); "
    "INSERT INTO newplatform.iam_user (id,display_name,enabled,profile_synced_at,created_at,updated_at) "
    "VALUES ('audit-other','Synthetic Other',TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP); "
    "INSERT INTO newplatform.iam_login_session (id,user_id,session_kind,expires_at,created_at,updated_at) "
    "VALUES ('" + other_session + "','audit-other','BROWSER',CURRENT_TIMESTAMP + INTERVAL '2 days',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
target_audit_id = snapshots[0]["auditId"]
req = urllib.request.Request(base + "/api/operations/audit-records/" + target_audit_id,
                             headers={"Authorization": "Bearer " + other_token})
try:
    with urllib.request.urlopen(req, timeout=30) as response:
        ordinary_detail_status = response.status
except urllib.error.HTTPError as error:
    ordinary_detail_status = error.code
http_log.write(json.dumps({"method": "GET", "path": "/api/operations/audit-records/" + target_audit_id,
                           "principal": "audit-other", "status": ordinary_detail_status, "expected": [403, 404]}) + "\n")
check(ordinary_detail_status in (403, 404), "ordinary other user cannot read admin audit detail")
req = urllib.request.Request(base + "/api/operations/audit-records.csv?resourceId=" + resource_id,
                             headers={"Authorization": "Bearer " + other_token})
with urllib.request.urlopen(req, timeout=30) as response:
    ordinary_csv_status = response.status
    ordinary_csv = response.read().decode("utf-8-sig")
http_log.write(json.dumps({"method": "GET", "path": "/api/operations/audit-records.csv?resourceId=" + resource_id,
                           "principal": "audit-other", "status": ordinary_csv_status, "csvDataRows": len(ordinary_csv.splitlines()) - 1}) + "\n")
check(len(ordinary_csv.splitlines()) == 1, "ordinary other user CSV contains header only")

private_input = "synthetic-audit-input-must-not-be-retained"
quota = {"subjectType": "GLOBAL", "maxCalls": -1, "extra": private_input}
ordinary = urllib.request.build_opener()
request("POST", "/api/operations/quotas", quota, expected=403,
        headers={"Authorization": "Bearer " + other_token}, opener=ordinary)
request("POST", "/api/operations/quotas", quota, expected=400)
for outcome, code in [("DENIED", "PERMISSION_DENIED"), ("FAILED", "VALIDATION_FAILED")]:
    filters = urllib.parse.urlencode({"action": "QUOTA_SAVED", "status": outcome})
    matches = request("GET", "/api/operations/audit-records?" + filters)
    check(len(matches) == 1 and matches[0]["status"] == outcome, f"quota {outcome} status filter")
    denied_detail = request("GET", "/api/operations/audit-records/" + matches[0]["id"])
    check(denied_detail["operation"]["errorCode"] == code and not denied_detail["resourceId"],
          f"quota {outcome} preserves only safe business error metadata")
    response_csv = request("GET", "/api/operations/audit-records.csv?" + filters + "&includeDetails=true",
                           headers={"Accept": "text/csv"})
    check(len(response_csv.splitlines()) == 2 and code in response_csv and private_input not in response_csv,
          f"quota {outcome} matching CSV shares the same projection")
    check(private_input not in json.dumps(denied_detail), "operation detail excludes rejected request data")
check(sql("SELECT COUNT(*) FROM newplatform.ops_audit_event WHERE details LIKE '%" + private_input + "%'") == "0",
      "rejected request data is absent from stored details")

integrity = request("GET", "/api/operations/audit-integrity")
check(integrity.get("status") == "CONSISTENT", "admin audit integrity validates chain after lifecycle and grants")
overview = request("GET", "/api/operations/overview?range=DAY")
check("summary" in overview and "trend" in overview, "operations overview smoke")
traces = request("GET", "/api/operations/traces?page=1&pageSize=10")
check("items" in traces and "total" in traces, "operations traces smoke")
usage = request("GET", "/api/operations/usage-records?page=1&pageSize=10")
check("items" in usage and "total" in usage, "operations usage records smoke")
mcp_calls = request("GET", "/api/operations/mcp-calls?page=1&pageSize=10")
check("items" in mcp_calls and "total" in mcp_calls, "operations MCP calls smoke")

def inject(statement, name):
    env = dict(os.environ, PGPASSWORD=pg_password)
    subprocess.check_call(["docker", "exec", "--env", "PGPASSWORD=" + pg_password, container,
                           "psql", "-X", "-U", "postgres", "-d", "postgres", "-v", "ON_ERROR_STOP=1", "-c", statement],
                          env=env, stdout=(out / (name + ".log")).open("w"), stderr=subprocess.STDOUT)

inject("ALTER TABLE newplatform.asset_revision ADD CONSTRAINT reject_business_save "
       "CHECK (name <> 'synthetic business save failure') NOT VALID", "business-save-failure-injection")
business_audit_count = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
request("POST", "/api/resources", {"type": "GRAPH", "name": "synthetic business save failure", "config": {}}, expected=500)
check(sql("SELECT count(*) FROM newplatform.asset_revision WHERE name='synthetic business save failure'") == "0",
      "failed business save leaves no partial revision")
check(int(sql("SELECT count(*) FROM newplatform.ops_audit_event")) == business_audit_count,
      "failed business save leaves no success audit")
inject("ALTER TABLE newplatform.asset_revision DROP CONSTRAINT reject_business_save", "business-save-constraint-removal")

inject("ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT reject_audit_probe CHECK (action_code <> 'RESOURCE_CREATED') NOT VALID",
       "audit-insert-failure-injection")
insert_audit_count_before = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
request("POST", "/api/resources", {"type": "GRAPH", "name": "synthetic audit insert failure", "config": {}}, expected=503)
insert_resource_count_after = int(sql("SELECT count(*) FROM newplatform.asset_revision WHERE name='synthetic audit insert failure'"))
insert_audit_count_after = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
check(insert_resource_count_after == 0,
      "audit insert failure rolls back resource revision")
check(insert_audit_count_after == insert_audit_count_before,
      "audit insert failure leaves no audit row")

inject("ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT reject_audit_probe", "audit-insert-constraint-removal")
head_sequence = int(sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'"))
inject(f"ALTER TABLE newplatform.ops_audit_chain_head ADD CONSTRAINT reject_head_probe CHECK (sequence = {head_sequence}) NOT VALID",
       "head-update-failure-injection")
head_audit_count_before = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
request("POST", "/api/resources", {"type": "GRAPH", "name": "synthetic audit head failure", "config": {}}, expected=503)
head_resource_count_after = int(sql("SELECT count(*) FROM newplatform.asset_revision WHERE name='synthetic audit head failure'"))
head_audit_count_after = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
head_sequence_after = int(sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'"))
check(head_resource_count_after == 0,
      "audit chain head update failure rolls back resource revision")
check(head_audit_count_after == head_audit_count_before,
      "audit chain head update failure rolls back audit insertion")
check(head_sequence_after == head_sequence,
      "audit chain head remains unchanged after failed update")

inject("ALTER TABLE newplatform.ops_audit_chain_head DROP CONSTRAINT reject_head_probe", "head-constraint-removal")
active = request("POST", "/api/resources", {"type": "GRAPH", "name": "synthetic batch rollback graph", "config": {}})
batch_bundle = request("POST", "/api/resource-bundles", {
    "name": "synthetic batch rollback bundle", "resourceIds": [active["id"]], "menuIds": []
})
grant_count_before = int(sql("SELECT count(*) FROM newplatform.auth_bundle_grant"))
audit_count_before_batch = int(sql("SELECT count(*) FROM newplatform.ops_audit_event"))
head_before_batch = int(sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'"))
inject("ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT reject_second_subject "
       """CHECK (action_code <> 'RESOURCE_BUNDLE_GRANTED' OR details NOT LIKE '%"subjectId":"audit-org-child"%') NOT VALID""",
       "batch-audit-failure-injection")
request("POST", "/api/resource-bundle-grants/batch", {
    "bundleId": batch_bundle["id"], "subjectType": "ORG", "subjectIds": ["audit-org-root", "audit-org-child"],
    "actions": ["USE"], "orgScope": "SUBTREE"
}, expected=503)
check(int(sql("SELECT count(*) FROM newplatform.auth_bundle_grant")) == grant_count_before,
      "failing second audit row rolls back both business grants")
check(int(sql("SELECT count(*) FROM newplatform.ops_audit_event")) == audit_count_before_batch,
      "failing second audit row rolls back the first audit row")
check(int(sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'")) == head_before_batch,
      "failing second audit row leaves the chain head unchanged")
inject("ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT reject_second_subject", "batch-audit-constraint-removal")
check(request("GET", "/api/operations/audit-integrity")["status"] == "CONSISTENT",
      "chain remains consistent after all fault injections")

report = {"result": "PASS", "assertions": checks, "postgres": sql("SELECT version()"),
          "httpMatrixSeconds": round(time.monotonic() - started, 2),
          "admin": "star", "resourceId": resource_id, "bundleId": bundle_id,
          "resourceSnapshots": snapshots, "ordinaryOtherUserDetailHttp": ordinary_detail_status,
          "ordinaryOtherUserCsvRows": len(ordinary_csv.splitlines()) - 1,
          "chainStatusBeforeFaultInjection": integrity.get("status"),
          "statusFilterRows": len(status_page["items"]), "overviewSummary": overview["summary"],
          "tracesTotal": traces["total"], "usageTotal": usage["total"], "mcpCallsTotal": mcp_calls["total"],
          "faultInjection": {
              "auditInsert": {"httpStatus": 503, "resourceRevisionsAfter": insert_resource_count_after,
                              "auditRowsBefore": insert_audit_count_before, "auditRowsAfter": insert_audit_count_after},
              "headUpdate": {"httpStatus": 503, "resourceRevisionsAfter": head_resource_count_after,
                             "auditRowsBefore": head_audit_count_before, "auditRowsAfter": head_audit_count_after,
                             "headSequenceBefore": head_sequence, "headSequenceAfter": head_sequence_after}}
          }
(out / "http-assertions.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
http_log.close()
print("OPERATIONS_AUDIT_HTTP_PASSED assertions=%d postgres=9.2" % checks)
(out / "exit.txt").write_text("exit_code=0\n")
PY

