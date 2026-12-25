package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** 菜单成员的事务装配，与既有功能资源成员和离线历史投影保持独立。 */
@Component
public final class BundleMenuData {
    private final BundleMenuMapper mapper;
    private final PersistenceSupport support;

    /** 注入固定菜单Mapper，沿用资源包的同一事务键。 */
    public BundleMenuData(BundleMenuMapper mapper, PersistenceSupport support) { this.mapper=mapper; this.support=support; }

    /** 批量装配资源包菜单列表，空集合无需访问数据库。 */
    public Map<String,List<String>> byBundles(List<String> bundleIds) {
        Map<String,List<String>> result=new HashMap<>();
        if (!bundleIds.isEmpty()) for (BundleMenuRow row:mapper.forBundles(bundleIds))
            result.computeIfAbsent(row.bundleId, id->new ArrayList<>()).add(row.menuId);
        return result;
    }

    /** 返回指定包有效菜单，老包未配置时返回空列表。 */
    public List<String> menuIds(String bundleId) { return byBundles(List.of(bundleId)).getOrDefault(bundleId,List.of()); }

    /** 同一包事务内原子更新成员；逻辑删除的历史行可以恢复，避免PG新版UPSERT语法。 */
    public void replace(String bundleId,List<String> menuIds) {
        support.locked("resource-bundle:"+bundleId,()->{
            Timestamp at=Timestamp.from(Instant.now()); mapper.clear(bundleId,at); int ordinal=0;
            for(String id:new LinkedHashSet<>(menuIds)){
                BundleMenuRow row=new BundleMenuRow();support.initialize(row);row.bundleId=bundleId;row.menuId=id;row.ordinal=ordinal++;row.updatedAt=at;
                if(mapper.restore(row)==0)mapper.insert(row);
            }
            return null;
        });
    }

    /** 每次请求读取当前有效授权，不缓存跨请求撤销结果。 */
    public List<String> effectiveMenuIds(String userId,List<String> orgIds) { return mapper.effectiveMenuIds(userId,orgIds); }
}
