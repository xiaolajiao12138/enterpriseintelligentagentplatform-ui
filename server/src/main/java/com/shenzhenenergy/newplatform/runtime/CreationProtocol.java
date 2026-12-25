package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.*;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.resource.SchemaLoader;
import com.shenzhenenergy.newplatform.core.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

public final class CreationProtocol {
    public static final String MODE = "ASSISTED_CREATION";
    public static final String CATALOG = "urn:newplatform:a2ui:resource-creation:0.8:1";
    public static final Set<String> ACTIONS = Set.of("clarify", "update_proposal", "confirm_create", "cancel_proposal");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Schema EVENTS = schema("ag-ui/schema.json", null);
    private static final Schema INPUT = schema("ag-ui/schema.json", "#/$defs/RunAgentInput");
    private static final Schema SERVER = schema("a2ui/server_to_client.json", null);
    private static final Schema CLIENT = schema("a2ui/client_to_server.json", null);
    private static final Schema COMPONENT = schema("creation-catalog.schema.json", null);

    private CreationProtocol() {}

    private static Schema schema(String file, String reference) {
        try (var stream = CreationProtocol.class.getResourceAsStream("/protocol/resource-creation/" + file)) {
            var document = (ObjectNode) JSON.readTree(Objects.requireNonNull(stream, file));
            if (reference != null) { document.remove("$id"); document.put("$ref", reference); }
            var loader = SchemaLoader.builder().fetchRemoteResources(false).build();
            return SchemaRegistry.withDefaultDialect(Dialects.getDraft202012(), builder -> builder.schemaLoader(loader)).getSchema(document);
        } catch (java.io.IOException error) { throw new IllegalStateException("协议快照无法读取：" + file, error); }
    }

    private static void validate(Schema schema, Object value) {
        var errors = schema.validate(JSON.valueToTree(value));
        if (!errors.isEmpty()) throw new ApiException(422, "PROTOCOL_INVALID", "消息不符合固定协议 Schema");
    }

    public static void input(Map<String, Object> value) {
        validate(INPUT, value);
        var forwarded = AgentExecution.object(value.get("forwardedProps"));
        var protocols = AgentExecution.object(forwarded.get("protocols"));
        if (!"1.0".equals(value.get("protocolVersion")) || value.containsKey("resume")
                || !"1.0".equals(protocols.get("agUi")) || !"0.8".equals(protocols.get("a2ui")) || !CATALOG.equals(protocols.get("catalogId"))) {
            throw new ApiException(406, "PROTOCOL_UNSUPPORTED", "仅支持 AG-UI 1.0、A2UI 0.8 和 creation-catalog/1");
        }
        if (!UsageService.strings(value.get("tools")).isEmpty() || !UsageService.strings(value.get("context")).isEmpty()
                || !Set.of("resourceId", "attachmentIds", "creationContext", "protocols").containsAll(forwarded.keySet())) {
            throw new ApiException(422, "PROTOCOL_INVALID", "客户端不能注入工具、上下文或管理身份");
        }
    }

    public static void event(Map<String, Object> value) { validate(EVENTS, value); }
    public static void action(Map<String, Object> value) {
        validate(CLIENT, value);
        if (value.containsKey("userAction") && !ACTIONS.contains(UsageService.text(AgentExecution.object(value.get("userAction")), "name"))) {
            throw new ApiException(422, "ACTION_UNSUPPORTED", "不支持的创建动作");
        }
    }
    public static void a2ui(Map<String, Object> value) {
        validate(SERVER, value);
        if (value.size() != 1) throw new ApiException(422, "PROTOCOL_INVALID", "A2UI 消息只能包含一个操作");
        if (value.containsKey("beginRendering") && !CATALOG.equals(AgentExecution.object(value.get("beginRendering")).get("catalogId"))) {
            throw new ApiException(406, "PROTOCOL_UNSUPPORTED", "不支持的组件目录");
        }
        Object components = AgentExecution.object(value.get("surfaceUpdate")).get("components");
        if (components instanceof List<?> entries) for (Object entry : entries) validate(COMPONENT, AgentExecution.object(entry).get("component"));
    }

    public static String fingerprint(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsString(sorted(value)).getBytes(StandardCharsets.UTF_8)));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static Object sorted(Object value) {
        if (value instanceof Map<?, ?> object) {
            var result = new TreeMap<String, Object>();
            object.forEach((key, item) -> result.put(key.toString(), sorted(item)));
            return result;
        }
        if (value instanceof List<?> list) return list.stream().map(CreationProtocol::sorted).toList();
        return value;
    }
}
