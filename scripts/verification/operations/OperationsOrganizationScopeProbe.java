package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.persistence.operations.OperationsFilter;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;

/** 将当前 OperationsMapper 的真实 BoundSql 与合成参数输出到隔离 SQL 夹具。 */
public final class OperationsOrganizationScopeProbe {
    private static final String NS = "com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper.";
    private static int emitted;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected generated SQL path");
        Configuration config = new Configuration();
        try (var input = Files.newInputStream(Path.of("server/src/main/resources/mapper/operations/OperationsMapper.xml"))) {
            new XMLMapperBuilder(input, config, "OperationsMapper.xml", config.getSqlFragments()).parse();
        }
        try (BufferedWriter out = Files.newBufferedWriter(Path.of(args[0]), StandardCharsets.UTF_8)) {
            out.write(fixtureSql());
            out.write("SELECT 'server-version|' || version();\n");
            for (String statement : List.of("queryUsage", "countUsage", "usageSummary", "usageTrend", "usageRanking",
                    "queryAudits", "countAudits", "queryTraces", "countTraces")) {
                emit(config, out, statement, "root", filter("root", false));
                emit(config, out, statement, "unfiltered", filter(null, false));
            }
            for (String orgId : List.of("disabled", "absent", "unsynced", "deleted", "missing")) {
                emit(config, out, "queryUsage", "invalid-" + orgId, filter(orgId, false));
            }
            emit(config, out, "queryUsage", "child", filter("child", false));
            emit(config, out, "queryUsage", "grand", filter("grand", false));
            emit(config, out, "queryUsage", "cycle", filter("cycle-a", false));
            emit(config, out, "countUsage", "cycle", filter("cycle-a", false));
            for (String statement : List.of("queryUsage", "queryAudits", "queryTraces")) {
                for (int page = 1; page <= 2; page++) {
                    OperationsFilter paging = filter("root", false);
                    paging.limit = 2;
                    paging.offset = (page - 1) * 2;
                    emit(config, out, statement, "page-" + page, paging);
                }
            }
            emit(config, out, "queryAudits", "audit-mcp", filter("root", true));
        }
        System.out.println("OPERATIONS_BOUND_SQL_EMITTED statements=" + emitted + " mapper=ACTUAL_XML");
    }

    private static OperationsFilter filter(String orgId, boolean mcpOnly) {
        OperationsFilter filter = new OperationsFilter();
        filter.orgId = orgId;
        filter.principalId = "employee";
        filter.limit = 100;
        filter.offset = 0;
        filter.mcpOnly = mcpOnly;
        return filter;
    }

    private static void emit(Configuration config, BufferedWriter out, String statement, String label,
                             OperationsFilter filter) throws Exception {
        if ("audit-mcp".equals(label)) filter.mcpOnly = true;
        BoundSql bound = config.getMappedStatement(NS + statement).getBoundSql(filter);
        String sql = bound.getSql().trim();
        StringBuilder rendered = new StringBuilder();
        int from = 0;
        for (ParameterMapping mapping : bound.getParameterMappings()) {
            int marker = sql.indexOf('?', from);
            if (marker < 0) throw new IllegalStateException("missing BoundSql placeholder " + mapping.getProperty());
            rendered.append(sql, from, marker).append(literal(value(filter, mapping.getProperty())));
            from = marker + 1;
        }
        rendered.append(sql.substring(from));
        String tag = statement + ":" + label;
        out.write("SELECT " + quote(tag + "|") + " || row_to_json(result)::text FROM (" + rendered + ") result;\n");
        emitted++;
    }

    private static Object value(OperationsFilter filter, String property) {
        try {
            return OperationsFilter.class.getField(property).get(filter);
        } catch (ReflectiveOperationException ignored) {
            return switch (property) {
                case "beforeAt", "from", "to" -> null;
                case "beforeId" -> "";
                default -> throw new IllegalArgumentException("unsupported BoundSql property " + property);
            };
        }
    }

    private static String literal(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        return quote(value.toString());
    }

    private static String quote(String value) { return "'" + value.replace("'", "''") + "'"; }

    private static String fixtureSql() {
        return """
            SET statement_timeout='5s';
            CREATE TABLE iam_org(id varchar(240) PRIMARY KEY,parent_id varchar(240),enabled boolean NOT NULL,directory_present boolean NOT NULL,synced_at timestamptz,status_cd varchar(12) NOT NULL);
            CREATE TABLE iam_user_org(user_id varchar(240),org_id varchar(240),status_cd varchar(12));
            CREATE TABLE runtime_run(id varchar(240) PRIMARY KEY,session_id varchar(240),owner_principal_id varchar(240),entry_resource_id varchar(240),run_status varchar(80),last_sequence bigint,accepted_at timestamptz,started_at timestamptz,finished_at timestamptz,error_code varchar(80),created_at timestamptz,updated_at timestamptz,status_cd varchar(12));
            CREATE TABLE meter_model_call(id varchar(240) PRIMARY KEY,call_id varchar(240),run_id varchar(240),execution_ref text,api_key_id varchar(240),request_id varchar(240),principal_id varchar(240),model_resource_id varchar(240),model_name text,provider_model text,capability varchar(80),model_version bigint,price_version text,accounting_status varchar(80),outcome varchar(80),started_at timestamptz,finished_at timestamptz,duration_ms bigint,input_tokens bigint,output_tokens bigint,total_tokens bigint,reserved_tokens bigint,token_bound_verified boolean,token_enforcement varchar(80),error_code varchar(80),status_cd varchar(12));
            CREATE TABLE meter_call_org(call_id varchar(240),org_id varchar(240),ordinal integer,status_cd varchar(12));
            CREATE TABLE ops_audit_event(id varchar(240) PRIMARY KEY,actor_ref text,run_id varchar(240),execution_ref text,resource_ref text,api_key_id varchar(240),request_id varchar(240),module varchar(80),action_code varchar(80),occurred_at timestamptz,duration_ms bigint,error_code varchar(80),error_type text,tool_name text,details text,body_field_mask integer,chain_sequence bigint,previous_hash text,event_hash char(64),hash_format_version integer,hash_body_json text,status_cd varchar(12),row_version bigint,created_at timestamptz,updated_at timestamptz);
            CREATE TABLE ops_audit_org(audit_id varchar(240),org_id varchar(240),ordinal integer,status_cd varchar(12));
            INSERT INTO iam_org VALUES
            ('root',NULL,true,true,'2026-01-01','VALID'),('child','root',true,true,'2026-01-01','VALID'),('grand','child',true,true,'2026-01-01','VALID'),('unrelated',NULL,true,true,'2026-01-01','VALID'),
            ('disabled','root',false,true,'2026-01-01','VALID'),('under-disabled','disabled',true,true,'2026-01-01','VALID'),('absent','root',true,false,'2026-01-01','VALID'),('under-absent','absent',true,true,'2026-01-01','VALID'),
            ('unsynced','root',true,true,NULL,'VALID'),('under-unsynced','unsynced',true,true,'2026-01-01','VALID'),('deleted','root',true,true,'2026-01-01','DELETED'),('under-deleted','deleted',true,true,'2026-01-01','VALID'),
            ('cycle-a','cycle-b',true,true,'2026-01-01','VALID'),('cycle-b','cycle-a',true,true,'2026-01-01','VALID');
            INSERT INTO meter_model_call VALUES
            ('call-root','c-root','run-snapshot','x',NULL,NULL,'employee','model-r','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-01','2026-01-01',1,1,1,10,0,true,'VERIFIED',NULL,'VALID'),
            ('call-child','c-child','run-snapshot','x',NULL,NULL,'employee','model-c','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-02','2026-01-02',1,1,1,20,0,true,'VERIFIED',NULL,'VALID'),
            ('call-grand','c-grand','run-fallback','x',NULL,NULL,'employee','model-g','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-03','2026-01-03',1,1,1,30,0,true,'VERIFIED',NULL,'VALID'),
            ('call-other','c-other','run-other','x',NULL,NULL,'employee','model-o','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-04','2026-01-04',1,1,1,40,0,true,'VERIFIED',NULL,'VALID'),
            ('call-disabled','c-disabled','run-disabled','x',NULL,NULL,'employee','model-d','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-05','2026-01-05',1,1,1,50,0,true,'VERIFIED',NULL,'VALID'),
            ('call-deleted','c-deleted','run-deleted','x',NULL,NULL,'employee','model-x','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-06','2026-01-06',1,1,1,60,0,true,'VERIFIED',NULL,'DELETED'),
            ('call-outsider','c-outsider','run-outsider','x',NULL,NULL,'intruder','model-z','m','p','CHAT',1,'v1','OK','SUCCEEDED','2026-01-08','2026-01-08',1,1,1,70,0,true,'VERIFIED',NULL,'VALID');
            INSERT INTO meter_call_org VALUES ('call-root','root',1,'VALID'),('call-child','child',1,'VALID'),('call-child','grand',2,'VALID'),('call-grand','grand',1,'VALID'),('call-other','unrelated',1,'VALID'),('call-disabled','under-disabled',1,'VALID'),('call-deleted','root',1,'VALID'),('call-outsider','root',1,'VALID');
            INSERT INTO meter_call_org VALUES ('call-disabled','under-absent',2,'VALID'),('call-disabled','under-unsynced',3,'VALID'),('call-disabled','under-deleted',4,'VALID'),('call-other','cycle-a',2,'VALID'),('call-other','cycle-b',3,'VALID');
            INSERT INTO iam_user_org VALUES ('employee','grand','VALID'),('employee','unrelated','VALID');
            INSERT INTO runtime_run VALUES
            ('run-snapshot','s','employee','res','SUCCEEDED',1,'2026-01-01','2026-01-01','2026-01-01',NULL,'2026-01-01','2026-01-01','VALID'),
            ('run-fallback','s','employee','res','SUCCEEDED',1,'2026-01-03','2026-01-03','2026-01-03',NULL,'2026-01-03','2026-01-03','VALID'),
            ('run-other','s','employee','res','SUCCEEDED',1,'2026-01-04','2026-01-04','2026-01-04',NULL,'2026-01-04','2026-01-04','VALID'),
            ('run-disabled','s','employee','res','SUCCEEDED',1,'2026-01-05','2026-01-05','2026-01-05',NULL,'2026-01-05','2026-01-05','VALID'),
            ('run-current','s','employee','res','SUCCEEDED',1,'2026-01-07','2026-01-07','2026-01-07',NULL,'2026-01-07','2026-01-07','VALID'),
            ('run-outsider','s','intruder','res','SUCCEEDED',1,'2026-01-08','2026-01-08','2026-01-08',NULL,'2026-01-08','2026-01-08','VALID');
            INSERT INTO ops_audit_event VALUES
            ('audit-root','employee',NULL,NULL,NULL,NULL,NULL,'MCP','CAPABILITY_SUCCEEDED','2026-01-01',NULL,NULL,NULL,'tool','{}',0,NULL,NULL,NULL,NULL,NULL,'VALID',1,'2026-01-01','2026-01-01'),
            ('audit-child','employee',NULL,NULL,NULL,NULL,NULL,'MCP','CAPABILITY_SUCCEEDED','2026-01-02',NULL,NULL,NULL,'tool','{}',0,NULL,NULL,NULL,NULL,NULL,'VALID',1,'2026-01-02','2026-01-02'),
            ('audit-grand','employee',NULL,NULL,NULL,NULL,NULL,'RUNTIME','RUN_SUCCEEDED','2026-01-03',NULL,NULL,NULL,NULL,'{}',0,NULL,NULL,NULL,NULL,NULL,'VALID',1,'2026-01-03','2026-01-03'),
            ('audit-other','employee',NULL,NULL,NULL,NULL,NULL,'MCP','CAPABILITY_SUCCEEDED','2026-01-04',NULL,NULL,NULL,'tool','{}',0,NULL,NULL,NULL,NULL,NULL,'VALID',1,'2026-01-04','2026-01-04'),
            ('audit-outsider','intruder',NULL,NULL,NULL,NULL,NULL,'MCP','CAPABILITY_SUCCEEDED','2026-01-08',NULL,NULL,NULL,'tool','{}',0,NULL,NULL,NULL,NULL,NULL,'VALID',1,'2026-01-08','2026-01-08');
            INSERT INTO ops_audit_org VALUES ('audit-root','root',1,'VALID'),('audit-child','child',1,'VALID'),('audit-child','grand',2,'VALID'),('audit-grand','grand',1,'VALID'),('audit-other','unrelated',1,'VALID'),('audit-outsider','root',1,'VALID');
            """;
    }
}
