package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.BundleMenuData;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 后端统一维护侧栏目录，并按资源包的个人和组织授权计算可见菜单。 */
@Service
public class NavigationService {
    /** 菜单标识稳定用于持久化；路径、分组和图标仅是前端展示元信息。 */
    private static final List<MenuItem> CATALOG=List.of(
            menu("workbench","/workbench","默认聊天","MessageSquareText","workspace","工作空间"),
            menu("agents","/agents","智能体","Bot","workspace","工作空间"),
            menu("files","/files","文件与成果","FolderOpen","workspace","工作空间"),
            menu("resources","/resources","资源与应用","Boxes","build","建设与协作"),
            menu("models","/models","模型供应商","Cpu","build","建设与协作"),
            menu("knowledge","/knowledge","知识中心","Library","build","建设与协作"),
            menu("graphs","/graphs","知识图谱","Network","build","建设与协作"),
            menu("workflows","/workflows","工作流","Workflow","build","建设与协作"),
            menu("schedules","/schedules","自动化任务","CalendarClock","build","建设与协作"),
            menu("resource-bundles","/resource-bundles","资源包与分配","PackageOpen","management","管理与服务"),
            menu("roles","/roles","角色管理","ShieldCheck","management","管理与服务"),
            menu("organization","/organization","组织与授权","Building2","management","管理与服务"),
            menu("api-keys","/api-keys","开放 API Key","KeyRound","management","管理与服务"),
            menu("api-key-audits","/api-key-audits","开放调用审计","ScrollText","management","管理与服务"),
            menu("operations","/operations","运行与治理","Activity","management","管理与服务"),
            menu("personal","/personal","个人中心","UserRound","management","管理与服务")
    );
    private final BundleMenuData menus;
    private final IdentityService identities;
    private final AccessData access;

    /** 使用实时身份与菜单领域查询，不从浏览器角色推导可见范围。 */
    public NavigationService(BundleMenuData menus,IdentityService identities,AccessData access) { this.menus=menus; this.identities=identities; this.access=access; }

    /**
     * 返回统一目录与当前菜单并集；知识中心对普通登录用户始终可见，其他入口仍按授权补齐。
     */
    public NavigationPermissions navigation(Actor supplied) {
        Actor actor=identities.current(supplied);
        Set<String> allowed=actor.apiKey()?new HashSet<>():actor.admin()?new HashSet<>(CATALOG.stream().map(MenuItem::id).toList()):new HashSet<>(menus.effectiveMenuIds(actor.userId(),actor.orgIds()));
        if(!actor.apiKey()&&!actor.admin()) {
            allowed.add("knowledge");
            for(String type:access.ownedResourceTypes(actor.userId()))allowed.add(switch(type){case "AGENT"->"agents";case "MODEL"->"models";case "KNOWLEDGE"->"knowledge";case "GRAPH"->"graphs";case "WORKFLOW"->"workflows";default->"resources";});
            if(actor.capable("RESOURCE_CREATE"))allowed.addAll(Set.of("resources","agents","models","knowledge","graphs","workflows"));
        }
        if(actor.admin()&&!actor.apiKey()) {
            var catalog=new java.util.ArrayList<>(CATALOG);
            catalog.add(menu("auth-integrations","/auth-integrations","认证接入管理","ShieldCheck","management","管理与服务"));
            allowed.add("auth-integrations");
            return new NavigationPermissions(List.copyOf(catalog),catalog.stream().map(MenuItem::id).filter(allowed::contains).toList());
        }
        return new NavigationPermissions(CATALOG,CATALOG.stream().map(MenuItem::id).filter(allowed::contains).toList());
    }

    /** 只接受现有侧栏菜单标识，拒绝将任意URL伪装成可分配菜单资源。 */
    public List<String> validateMenuIds(List<String> ids) {
        Set<String> known=new HashSet<>(CATALOG.stream().map(MenuItem::id).toList());
        List<String> selected=ids.stream().map(String::trim).filter(id->!id.isBlank()).distinct().toList();
        if(!known.containsAll(selected))throw new ApiException(400,"VALIDATION_FAILED","存在未知菜单资源");
        return selected;
    }

    /**
     * 授权审计复用固定目录名称，不刷新身份或展开用户权限。
     */
    public static List<MenuItem> menuCatalog() {
        return CATALOG;
    }

    private static MenuItem menu(String id,String to,String label,String icon,String groupId,String groupLabel) { return new MenuItem(id,to,label,icon,groupId,groupLabel); }

    /** 侧栏菜单的稳定标识、链接及所属分组，不承载功能资源操作权限。 */
    public record MenuItem(String id,String to,String label,String icon,String groupId,String groupLabel) {}
    /** 菜单目录供资源包选择器复用，menuIds是当前登录用户的后端授权结果。 */
    public record NavigationPermissions(List<MenuItem> catalog,List<String> menuIds) {}
}
