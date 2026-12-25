package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import java.net.URI;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** 能力模块共用的配置读取、Schema和受控路径规则。 */
final class CapabilitySupport {
    static final ObjectMapper JSON = new ObjectMapper();
    private CapabilitySupport() {}
    static String text(Map<String, Object> m, String k) { return Objects.toString(m.get(k), ""); }
    static String text(Map<String, Object> m, String k, String fallback) { String s=text(m,k); return s.isBlank()?fallback:s; }
    @SuppressWarnings("unchecked") static Map<String,Object> object(Map<String,Object> m,String k) {
        Object o=m.get(k); return o instanceof Map<?,?> ? (Map<String,Object>)o : Map.of();
    }
    static List<String> strings(Map<String,Object> m,String k) {
        Object o=m.get(k); return o instanceof List<?> l?l.stream().map(String::valueOf).toList():List.of();
    }
    static int seconds(Map<String,Object> c) { Object o=c.getOrDefault("timeoutSeconds",60); if(!(o instanceof Number n)||n.longValue()<1||n.longValue()>600)throw error(422,"VALIDATION_FAILED","timeoutSeconds须为1至600之间的数字");return n.intValue(); }
    static Map<String,Object> resource(ExecutionScope scope,String id) {
        var r=scope.resources().get(id); if(r==null) throw error(403,"PERMISSION_DENIED","运行快照未绑定该能力"); return r;
    }
    static void schema(Map<String,Object> schema,Object args) {
        if(schema.isEmpty()) throw error(422,"VALIDATION_FAILED","能力缺少参数Schema");
        // 禁用远程引用，避免校验器访问配置外的网络或本地文件；本地 $defs/$ref 仍由标准验证器处理。
        rejectRemoteRefs(schema);
        try {
            var errors=SchemaRegistry.withDefaultDialect(Dialects.getDraft202012()).getSchema(JSON.valueToTree(schema)).validate(JSON.valueToTree(args));
            if(!errors.isEmpty()) throw error(422,"VALIDATION_FAILED",errors.stream().map(e->e.getMessage()).limit(6).reduce((a,b)->a+"; "+b).orElse("参数不符合Schema"));
        } catch(ApiException e) { throw e; } catch(Exception e) { throw error(422,"VALIDATION_FAILED","参数Schema无效"); }
    }
    private static void rejectRemoteRefs(Object value) {
        if(value instanceof Map<?,?> m) for(var e:m.entrySet()) { if("$ref".equals(e.getKey())&&!String.valueOf(e.getValue()).startsWith("#")) throw error(422,"VALIDATION_FAILED","Schema仅支持包内引用"); rejectRemoteRefs(e.getValue()); }
        else if(value instanceof List<?> l) l.forEach(CapabilitySupport::rejectRemoteRefs);
    }
    static URI httpUri(String value) {
        try { URI u=URI.create(value); if(!Set.of("http","https").contains(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null||u.getFragment()!=null) throw new IllegalArgumentException(); return u; }
        catch(Exception e) { throw error(422,"VALIDATION_FAILED","必须配置不含凭证的HTTP(S)地址"); }
    }
    static Path within(Path root,String relative) {
        Path p=root.resolve(relative).normalize(); if(!p.startsWith(root)||Path.of(relative).isAbsolute()) throw error(422,"VALIDATION_FAILED","路径越出能力目录"); return p;
    }
    static String hash(byte[] bytes) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); } catch(Exception e) { throw new IllegalStateException(e); } }
    static String json(Object value) { try { return JSON.writeValueAsString(value); } catch(Exception e) { throw error(500,"SERIALIZATION_FAILED","无法编码能力数据"); } }
    static Map<String,Object> parse(String value) { try { return JSON.readValue(value,new TypeReference<>(){}); } catch(Exception e) { throw error(502,"MODEL_OUTPUT_INVALID","下游返回无效JSON对象"); } }
    static ApiException error(int status,String code,String message) { return new ApiException(status,code,message); }
}
