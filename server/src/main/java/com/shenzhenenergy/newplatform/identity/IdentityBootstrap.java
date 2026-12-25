package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.BundleMenuData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.role.RoleData;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 只预置平台角色和菜单包，不再生成模拟人员、部门或其角色分配。
 */
@Component
public class IdentityBootstrap implements ApplicationRunner {
    private final IdentityData store;
    private final RoleData roles;
    private final AccessData bundles;
    private final BundleMenuData menus;

    public IdentityBootstrap(IdentityData store, RoleData roles, AccessData bundles, BundleMenuData menus) {
        this.store = store;
        this.roles = roles;
        this.bundles = bundles;
        this.menus = menus;}
    @Override public void run(ApplicationArguments arguments){
        if(!"newplatform".equals(store.currentSchema()))throw new IllegalStateException("数据库必须连接独立newplatform schema");
        store.ensurePrincipal("system:platform","SYSTEM");
        menuBundle("platform-member-menus","成员工作空间",List.of("workbench","agents","files","personal"));
        menuBundle("platform-builder-menus","建设与分配入口",List.of("workbench","agents","files","resources","models","knowledge","graphs","workflows","schedules","resource-bundles","organization","personal"));
        menuBundle("platform-allocator-menus","资源分配入口",List.of("workbench","agents","files","resource-bundles","organization","personal"));
        roles.seed("platform-admin","ADMIN","平台管理员","PLATFORM_ADMIN",List.of(),null);
        roles.seed("platform-builder","BUILDER","资源建设与分配","",List.of("RESOURCE_CREATE","BUNDLE_MANAGE","AUTHORIZATION_ASSIGN"),"platform-builder-menus");
        roles.seed("platform-member","MEMBER","企业成员","",List.of(),"platform-member-menus");
        roles.seed("platform-resource-builder","RESOURCE_BUILDER","资源建设者","",List.of("RESOURCE_CREATE"),"platform-member-menus");
        roles.seed("platform-resource-allocator","RESOURCE_ALLOCATOR","资源分配员","",List.of("BUNDLE_MANAGE","AUTHORIZATION_ASSIGN"),"platform-allocator-menus");
    }
    private void menuBundle(String id,String name,List<String> menuIds){if(bundles.hasResourceBundleRecord(id))return;bundles.locked(id,()->{bundles.createResourceBundle(id,"system:platform",id,Map.of("name",name,"description","平台预置菜单包","resourceIds",List.of()));menus.replace(id,menuIds);return null;});}
}
