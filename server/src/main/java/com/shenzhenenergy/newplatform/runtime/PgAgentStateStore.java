package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Component;

/** 通过平台 Mapper 存储实现 AgentScope 原生状态接口，所有锁仅覆盖短数据库操作。 */
@Component
public final class PgAgentStateStore implements AgentStateStore {
    private static final String KIND = "runtime-agent-state";
    private final RuntimeData records;

    /** 注入 PostgreSQL 9.2 兼容的原生状态专用存储。 */
    public PgAgentStateStore(RuntimeData records) { this.records = records; }

    static String key(Object... parts) {
        return UUID.nameUUIDFromBytes(JsonUtils.getJsonCodec().toJson(parts).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String slot(String user, String session, String key) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("sessionId不能为空");
        return key(user, session, key);
    }

    /** 保存完整单值状态，并原子推进版本。 */
    @Override public void save(String user, String session, String key, State value) {
        saveIfVersion(user, session, key, value, UNVERSIONED);
    }

    /** 本实现支持原生 CAS，缺失状态版本为零。 */
    @Override public boolean supportsVersioning() { return true; }

    /** 读取指定状态及对应持久版本。 */
    @Override public <T extends State> VersionedState<T> getVersioned(String user, String session, String key, Class<T> type) {
        return active(slot(user, session, key))
                .map(d -> new VersionedState<>(decode(d, type), ((Number)d.data().get("stateVersion")).longValue()))
                .orElseGet(() -> new VersionedState<>(null, 0));
    }

    /** 加键锁比较状态版本；冲突不写入，返回原生 UNVERSIONED 标志。 */
    @Override public long saveIfVersion(String user, String session, String key, State value, long expected) {
        String id = slot(user, session, key);
        return records.locked(KIND + ":" + id, () -> {
            long version = active(id).map(d -> ((Number)d.data().get("stateVersion")).longValue()).orElse(0L);
            if (expected != UNVERSIONED && expected != version) return UNVERSIONED;
            Map<String,Object> data = envelope(user, session, key);
            data.put("json", JsonUtils.getJsonCodec().toJson(value));
            data.put("stateVersion", version + 1);
            data.put("list", false);
            records.saveAgentState(id, user, session, data);
            return version + 1;
        });
    }

    /** 列表按原生完整替换语义存储，追加/缩短均不会遗留旧消息。 */
    @Override public void save(String user, String session, String key, List<? extends State> values) {
        String id = slot(user, session, key);
        records.locked(KIND + ":" + id, () -> {
            Map<String,Object> data = envelope(user, session, key);
            data.put("items", values.stream().map(v -> JsonUtils.getJsonCodec().toJson(v)).toList());
            data.put("list", true);
            data.put("stateVersion", active(id).map(d -> ((Number)d.data().getOrDefault("stateVersion",0)).longValue()+1).orElse(1L));
            records.saveAgentState(id, user, session, data);
            return null;
        });
    }

    /** 获取单个原生状态，使用框架自身 JSON codec 保留消息多态信息。 */
    @Override public <T extends State> Optional<T> get(String user, String session, String key, Class<T> type) {
        return active(slot(user, session, key)).map(d -> decode(d,type));
    }

    /** 获取列表状态；不存在时返回空列表。 */
    @Override public <T extends State> List<T> getList(String user, String session, String key, Class<T> type) {
        return active(slot(user,session,key)).map(d -> {
            List<?> items = (List<?>) d.data().getOrDefault("items", List.of());
            return items.stream().map(v -> JsonUtils.getJsonCodec().fromJson(v.toString(),type)).toList();
        }).orElseGet(List::of);
    }

    /** 判断用户命名空间内是否已有会话状态。 */
    @Override public boolean exists(String user, String session) { return entries(user,session).size() > 0; }

    /** 仅删除指定用户会话的状态记录。 */
    @Override public void delete(String user, String session) { entries(user,session).forEach(d -> delete(user,session,d.data().get("key").toString())); }

    /** 删除单个状态键。 */
    @Override public void delete(String user, String session, String key) {
        String id=slot(user,session,key);records.locked(KIND+":"+id,()->{records.findAgentState(id).ifPresent(d->{Map<String,Object> value=envelope(user,session,key);value.put("deleted",true);records.saveAgentState(id,user,session,value);});return null;});
    }

    /** 返回指定用户的会话集合，匿名用户与具体用户名严格隔离。 */
    @Override public Set<String> listSessionIds(String user) {
        Set<String> ids = new TreeSet<>();
        records.listAgentStatesByOwner(user).stream()
                .forEach(d -> ids.add(d.data().get("sessionId").toString()));
        return ids;
    }

    private List<RecordDocument> entries(String user,String session) {
        return records.listAgentStatesByNamespace(user,session);
    }
    private Map<String,Object> envelope(String user,String session,String key) {
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("serializationVersion",1); m.put("userId",user); m.put("sessionId",session); m.put("key",key);
        return m;
    }
    private <T extends State> T decode(RecordDocument d, Class<T> type) {
        return JsonUtils.getJsonCodec().fromJson(d.data().get("json").toString(),type);
    }
    private Optional<RecordDocument> active(String id){return records.findAgentState(id).filter(d->!Boolean.TRUE.equals(d.data().get("deleted")));}
}
