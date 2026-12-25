package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.*;
import org.springframework.stereotype.Component;

/** 原生远程文件系统 KV 适配，完整 namespace 元组参与键编码，避免跨用户/会话冲突。 */
@Component
public final class PgNativeBaseStore implements BaseStore {
    private static final String KIND = "runtime-native-file";
    private final RuntimeData records;

    /** 使用明确的原生文件实体 Mapper，不运行官方自动建表逻辑。 */
    public PgNativeBaseStore(RuntimeData records) { this.records = records; }

    /** 根据完整命名空间和键读取文件项及版本。 */
    @Override public StoreItem get(List<String> ns,String key) {
        return records.findNativeFile(PgAgentStateStore.key(ns,key)).filter(d->!Boolean.TRUE.equals(d.data().get("deleted"))).map(d -> new StoreItem(key,object(d.data().get("value")),((Number)d.data().get("storeVersion")).longValue())).orElse(null);
    }

    /** 原子替换文件并单调推进原生版本。 */
    @Override public void put(List<String> ns,String key,Map<String,Object> value) { write(ns,key,value,-1); }

    /** 比较版本更新；零表示仅在不存在时创建。 */
    @Override public boolean putIfVersion(List<String> ns,String key,Map<String,Object> value,long expected) { return write(ns,key,value,expected); }

    /** 按完整 namespace 确定性排序分页，不进行字符串前缀越界匹配。 */
    @Override public List<StoreItem> search(List<String> ns,int limit,int offset) {
        if(limit < 0 || offset < 0) throw new IllegalArgumentException("分页参数不能为负");
        return records.listNativeFilesByNamespace(ns,limit,offset).stream()
                .map(d -> new StoreItem(d.data().get("key").toString(),object(d.data().get("value")),((Number)d.data().get("storeVersion")).longValue())).toList();
    }

    /** 逻辑删除当前 namespace 内的单项。 */
    @Override public void delete(List<String> ns,String key) {
        String id=PgAgentStateStore.key(ns,key);records.locked(KIND+":"+id,()->{records.findNativeFile(id).ifPresent(d->records.saveNativeFile(id,null,null,Map.of("namespace",List.copyOf(ns),"key",key,"deleted",true)));return null;});
    }

    private boolean write(List<String> ns,String key,Map<String,Object> value,long expected) {
        String id=PgAgentStateStore.key(ns,key);
        return records.locked(KIND+":"+id,()-> {
            StoreItem old=get(ns,key); long version=old==null?0:old.version();
            if(expected >= 0 && expected != version) return false;
            records.saveNativeFile(id,null,null,Map.of("serializationVersion",1,"namespace",List.copyOf(ns),"key",key,"value",value,"storeVersion",version+1));
            return true;
        });
    }
    @SuppressWarnings("unchecked") private Map<String,Object> object(Object v) { return (Map<String,Object>)v; }
}
