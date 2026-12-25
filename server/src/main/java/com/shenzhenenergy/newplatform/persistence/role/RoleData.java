package com.shenzhenenergy.newplatform.persistence.role;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 角色关系只属于平台，用户中心资料同步不修改平台授权。
 */
@Component
public final class RoleData {
    private final RoleMapper mapper;
    private final PersistenceSupport support;
    public RoleData(RoleMapper mapper,PersistenceSupport support){this.mapper=mapper;this.support=support;}
    public <T>T locked(String id,Supplier<T> work){return support.locked("role:"+id,work);}
    public RoleRow get(String id){RoleRow row=mapper.find(id);if(row==null||!"VALID".equals(row.statusCd))throw new ApiException(404,"NOT_FOUND","角色不存在");return row;}
    /** 仅安装引导使用，既有角色和分配绝不因重启恢复。 */
    public void seed(String id,String code,String name,String systemRole,List<String> capabilities,String bundleId){
        if(mapper.find(id)!=null)return;
        locked(id, () -> {
            RoleRow row = new RoleRow();
            row.id = id;
            support.initialize(row);
            row.code = code;
            row.name = name;
            row.description = "PLATFORM_ADMIN".equals(systemRole) ? "系统预置，不可编辑，无需资源包" : "平台预置，可由管理员维护";
            row.enabled = true;
            row.systemRole = systemRole;
            row.createdBy = "system:platform";
            mapper.insert(row);
            for(String capability:capabilities)mapper.capability(id,capability);
            if(bundleId!=null){mapper.bundle(id,bundleId);mapper.action(id,bundleId,"USE");}return null;});
    }
    /** 认证边界确认无有效角色后补成员；管理员停用或删除默认角色时不恢复。 */
    public boolean assignDefaultMember(String userId){
        return assignDefaultMember(userId, false);
    }

    /**
     * 预绑定人员首次实际登录时初始化成员角色，保留已撤销的分配历史。
     */
    public boolean assignInitialDefaultMember(String userId) {
        return assignDefaultMember(userId, true);
    }

    private boolean assignDefaultMember(String userId, boolean initialOnly) {
        return locked("platform-member", () -> {
            var member = mapper.find("platform-member");
            if (member == null || !member.enabled || !"VALID".equals(member.statusCd)) return false;
            boolean assigned = initialOnly ? mapper.hasAssignmentHistory(member.id, userId)
                    : !mapper.assignments(member.id, "USER", userId).isEmpty();
            if (!assigned) assign(member.id, "USER", userId, "SELF", "system:platform");
            return true;
        });
    }

    /**
     * 显式配置的真实ID只引导一次，既有分配被撤销后不自动恢复。
     */
    public boolean bootstrapAdmin(String userId) {
        return locked("platform-admin", () -> {
            var role = mapper.find("platform-admin");
            if (role == null || !role.enabled || !"VALID".equals(role.statusCd) || !"PLATFORM_ADMIN".equals(role.systemRole) || mapper.hasAssignmentHistory(role.id, userId))
                return false;
            assign(role.id, "USER", userId, "SELF", "system:platform");
            return true;
        });
    }
    public List<Map<String,Object>> list(){return mapper.list().stream().map(this::view).toList();}
    public Map<String,Object> view(RoleRow row){
        var result=new LinkedHashMap<String,Object>();result.put("id",row.id);result.put("code",row.code);result.put("name",row.name);result.put("description",row.description);result.put("enabled",row.enabled);result.put("systemRole",row.systemRole);result.put("recordVersion",row.version);result.put("capabilities",mapper.capabilities(row.id));
        result.put("bundles",mapper.bundles(row.id).stream().map(bundle->Map.of("bundleId",bundle.get("bundleId"),"bundleName",bundle.get("bundleName"),"actions",mapper.actions(row.id,String.valueOf(bundle.get("bundleId"))))).toList());return result;
    }
    public Map<String,Object> save(String id,String creator,Map<String,Object> input,RoleRow old){
        if(mapper.codeExists(Values.text(input,"code"),id))throw new ApiException(409,"ROLE_CODE_EXISTS","角色编码已存在");
        RoleRow row=new RoleRow();row.id=id;if(old==null)support.initialize(row);else support.updated(row,old);
        row.code=Values.text(input,"code");row.name=Values.text(input,"name");row.description=Values.text(input,"description");row.enabled=Values.bool(input,"enabled",true);row.systemRole=old==null?"":old.systemRole;row.createdBy=old==null?creator:old.createdBy;
        if(old==null)mapper.insert(row);else support.changed(mapper.update(row,old.version));
        mapper.clearCapabilities(id);for(String capability:Values.strings(input,"capabilities"))mapper.capability(id,capability);
        mapper.clearActions(id);mapper.clearBundles(id);
        for(Object item:(List<?>)input.get("bundles")){Map<String,Object> bundle=support.map(item);String bundleId=Values.text(bundle,"bundleId");mapper.bundle(id,bundleId);for(String action:Values.strings(bundle,"actions"))mapper.action(id,bundleId,action);}
        return view(row);
    }
    public List<Map<String,Object>> assignments(String roleId,String type,String subject){return mapper.assignments(roleId,type,subject).stream().map(this::assignmentView).toList();}
    public Map<String,Object> assign(String roleId,String type,String subject,String scope,String grantedBy){
        RoleAssignmentRow row=new RoleAssignmentRow();row.id=Values.id();support.initialize(row);row.roleId=roleId;row.subjectType=type;row.subjectUserId="USER".equals(type)?subject:null;row.subjectOrgId="ORG".equals(type)?subject:null;row.orgScope=scope;row.grantedBy=grantedBy;
        if(mapper.assigned(row))throw new ApiException(409,"ROLE_ALREADY_ASSIGNED","已存在相同角色分配");mapper.assign(row);row.roleName=get(roleId).name;return assignmentView(row);
    }
    public RoleAssignmentRow assignment(String id){var row=mapper.assignment(id);if(row==null||!"VALID".equals(row.statusCd))throw new ApiException(404,"NOT_FOUND","角色分配不存在");return row;}
    public void revoke(String id){mapper.revoke(id);
    }

    private Map<String, Object> assignmentView(RoleAssignmentRow row) {
        var d = new LinkedHashMap<String, Object>();
        String subject = "USER".equals(row.subjectType) ? row.subjectUserId : row.subjectOrgId;
        d.put("id", row.id);
        d.put("roleId", row.roleId);
        d.put("roleName", row.roleName);
        d.put("subjectType", row.subjectType);
        d.put("subjectId", subject);
        d.put("subjectName", row.subjectName == null || row.subjectName.isBlank() ? subject : row.subjectName);
        d.put("orgScope", row.orgScope);
        d.put("grantedBy", row.grantedBy);
        d.put("createdAt", support.instant(row.createdAt));return d;}
}
