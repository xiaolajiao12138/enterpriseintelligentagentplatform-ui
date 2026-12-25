package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** identity领域明确实体存储；接口聚合由列与关系装配，在线不通过kind路由。 */
@Component
public final class IdentityData implements LegacyImportHandler {
    private final IdentityMapper mapper;
    private final PersistenceSupport p;
    /** 注入固定领域Mapper与短事务支持。 */
    public IdentityData(IdentityMapper mapper,PersistenceSupport p){this.mapper=mapper;this.p=p;}
    /** 在现有业务键上保持跨实体短事务，调用者不可在锁中联网。 */
    public <T>T locked(String key,Supplier<T> work){return p.locked(key,work);}
    /** 明确DTO到接口对象的类型转换。 */
    public Map<String,Object> map(Object value){return p.map(value);}
    /** 读取当前schema供既有启动与健康检查使用。 */
    public String currentSchema(){return p.currentSchema();}
    /** 仅登记统一主体，不创建可登录人员、组织成员、角色或资源权限。 */
    public void ensurePrincipal(String id,String type){p.locked("principal:"+id,()->{principal(id,type,null);return null;});}
    /** 离线迁移服务主体时保留Key自身的原始元数据，仅供迁移映射使用。 */
    public void importPrincipal(String id,String type,LegacyRecord source){p.locked("principal:"+id,()->{principal(id,type,source);return null;});}
    private void principal(String id,String type,LegacyRecord source){
        checkId(id);
        if(!Set.of("USER","API_KEY","SYSTEM").contains(type))throw new ApiException(400,"VALIDATION_FAILED","主体标识或类型无效");
        PrincipalRow old=mapper.findPrincipal(id);
        if(old!=null){
            if(!type.equals(old.principalType))throw new ApiException(409,"PRINCIPAL_TYPE_CONFLICT","主体类型冲突");
            // 迁移可能先登记引用；真实用户/Key到达后以其源元数据补齐派生主体，不能保留迁移当天的假历史。
            if(source!=null){PrincipalRow imported=new PrincipalRow();p.initialize(imported,source);imported.id=id;imported.principalType=type;if(!p.map(imported).equals(p.map(old)))p.changed(mapper.updatePrincipal(imported,old.version));}
            return;
        }
        PrincipalRow row=new PrincipalRow();if(source==null)p.initialize(row);else p.initialize(row,source);row.id=id;row.principalType=type;mapper.insertPrincipal(row);
    }
    /** 读取有效组织；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findOrganization(String id) {
        checkId(id);
        OrganizationRow row = mapper.findOrganization(id);
        return row == null || !"VALID".equals(row.statusCd) || !row.enabled || !row.directoryPresent || row.syncedAt == null ? Optional.empty() : Optional.of(document(row));
    }

    /**
     * 同步依赖判定包含已停用或全量缺席的真实部门，不能通过查人补查恢复目录资格。
     */
    public Optional<RecordDocument> findSynchronizedOrganization(String id) {
        checkId(id);
        OrganizationRow row = mapper.findOrganization(id);
        return row == null || !"VALID".equals(row.statusCd) || row.syncedAt == null ? Optional.empty() : Optional.of(document(row));
    }

    /**
     * 目录同步需要区分未同步的部门与本地删除记录。
     */
    public DirectoryOrganization directoryOrganization(String id) {
        checkId(id);
        OrganizationRow row = mapper.findOrganization(id);
        if (row == null) return new DirectoryOrganization("", false, false);
        return new DirectoryOrganization(text(row.parentId), "VALID".equals(row.statusCd) && row.syncedAt != null,
                "DELETED".equals(row.statusCd));
    }

    public Set<String> deletedDirectoryUsers(List<String> ids) {
        return ids.isEmpty() ? Set.of() : Set.copyOf(mapper.deletedDirectoryUsers(ids));
    }

    /**
     * 批量查找自身或本地祖先已删除的部门。
     */
    public Set<String> deletedDirectoryBranches(List<String> ids) {
        return ids.isEmpty() ? Set.of() : Set.copyOf(mapper.deletedDirectoryBranches(ids));
    }

    public record DirectoryOrganization(String parentId, boolean synchronizedEntry, boolean deleted) {
    }
    /** 读取必需组织，维持原NOT_FOUND语义。 */
    public RecordDocument getOrganization(String id){return findOrganization(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效组织，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listOrganizations(){return mapper.listOrganizations().stream().map(this::document).toList();
    }

    /**
     * 按直属层或文本查询组织；只装配数据库返回的当前页及对应祖先路径。
     */
    public List<RecordDocument> queryOrganizations(OrganizationListFilter filter, PageRequest page) {
        return mapper.queryOrganizations(filter, page).stream().map(this::document).toList();}
    /** 统计与组织列表相同条件的有效组织总数。 */
    public long countOrganizations(OrganizationListFilter filter) {
        return mapper.countOrganizations(filter);
    }

    /**
     * 按指定ID一次读取有效组织及其祖先投影，空选择不访问数据库。
     */
    public List<RecordDocument> organizationsByIds(List<String> ids) {
        return ids.isEmpty() ? List.of() : mapper.organizationsByIds(ids).stream().map(this::document).toList();
    }

    /**
     * 查询有效本级与全部有效下级ID，仅用于人员筛选，不改变组织授权范围。
     */
    public List<String> organizationSubtreeIds(String id) {
        return mapper.organizationSubtreeIds(id);}
    /** 创建组织；参数保持既有聚合接口契约。 */
    public RecordDocument createOrganization(String id,String ownerId,String resourceId,Map<String,Object> data){return writeOrganization(id,ownerId,resourceId,data,true,null);}
    /** 保存组织并在同一短事务内同步多值关系。 */
    public RecordDocument saveOrganization(String id,String ownerId,String resourceId,Map<String,Object> data){return writeOrganization(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除组织，不删除历史关系与其他授权来源。 */
    public void deleteOrganization(String id){checkId(id);p.locked("organization:"+id,()-> {
        mapper.deleteOrganization(id);
        return null;
    });
    }

    /**
     * 仅在完整且非空的目录批次事务中调用；失败批次不可标记缺席。
     */
    public void markMissingOrganizations(String batchId) {
        checkId(batchId);mapper.markMissingOrganizations(batchId);}
    private RecordDocument writeOrganization(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("organization:"+id,()->{
            OrganizationRow old=mapper.findOrganization(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))
                throw new ApiException(409, "DELETED_RECORD", "已删除记录不可隐式恢复");
            OrganizationRow row = old == null ? new OrganizationRow() : p.convert(old, OrganizationRow.class);
            row.id=id;
            if(old!=null)row.syncedAt=old.syncedAt;
            if(source!=null)p.initialize(row,source);else if (old == null) p.initialize(row);
            else p.updated(row, old);
            if (data.containsKey("parentId")) row.parentId = nullable(Values.text(data, "parentId"));
            if (data.containsKey("directorySource")) row.directorySource = Values.text(data,"directorySource");
            else if(old==null)row.directorySource="USERHUB";
            if (data.containsKey("name") || old == null) row.name = Values.text(data, "name");
            if (data.containsKey("type") || old == null) row.orgType = Values.text(data, "type");
            if (data.containsKey("code")) row.code = Values.text(data, "code", null);
            if (data.containsKey("companyId")) row.companyId = Values.text(data, "companyId", null);
            if (data.containsKey("companyName")) row.companyName = Values.text(data, "companyName", null);
            if (data.containsKey("parentName")) row.parentName = Values.text(data, "parentName", null);
            if (data.containsKey("description")) row.description = Values.text(data, "description", null);
            if (data.containsKey("fullName")) row.fullName = Values.text(data, "fullName", null);
            if (data.containsKey("state")) row.state = Values.text(data, "state", null);
            if (data.containsKey("level"))
                row.level = data.get("level") == null ? null : Values.number(data, "level", 0);
            if (data.containsKey("isLeaf"))
                row.isLeaf = data.get("isLeaf") == null ? null : Math.toIntExact(Values.number(data, "isLeaf", 0));
            if (data.containsKey("deleted"))
                row.deleted = data.get("deleted") == null ? null : Math.toIntExact(Values.number(data, "deleted", 0));
            if (data.containsKey("enabled")) row.enabled = Values.bool(data, "enabled", false);
            if (data.containsKey("directoryPresent"))
                row.directoryPresent = Values.bool(data, "directoryPresent", false);
            if (data.containsKey("syncedAt")) row.syncedAt = p.timestamp(Values.text(data, "syncedAt"));
            if (data.containsKey("syncBatch"))row.syncBatch=Values.text(data,"syncBatch",null);
            if(source!=null)metadata(source,null,null);
            if(old==null)mapper.insertOrganization(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateOrganization(row,old.version));}
            return document(row);
        });
    }
    private RecordDocument document(OrganizationRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("name",row.name);
        data.put("parentId", text(row.parentId));
        data.put("type", row.orgType);
        data.put("directorySource",row.directorySource);
        data.put("code", row.code);
        data.put("companyId", row.companyId);
        data.put("companyName", row.companyName);
        data.put("parentName", row.parentName);
        data.put("description", row.description);
        data.put("fullName", row.fullName);
        data.put("state", row.state);
        data.put("level", row.level);
        data.put("isLeaf", row.isLeaf);
        data.put("deleted", row.deleted);
        data.put("enabled", row.enabled);
        data.put("directoryPresent", row.directoryPresent);
        data.put("syncedAt", p.instant(row.syncedAt));
        data.put("syncBatch", row.syncBatch);
        if (row.pathJson != null) {
            data.put("hasChildren",row.hasChildren);data.put("path",p.list(row.pathJson));}
        return p.document("organization", row, null, null, data);
    }

    /**
     * 读取有效人员；不存在或墓碑返回空。
     */
    public Optional<RecordDocument> findUser(String id) {
        checkId(id);
        UserRow row = mapper.findUser(id);
        return row == null || !"VALID".equals(row.statusCd) || (row.profileSyncedAt==null&&!"AUTH_CONNECTOR".equals(row.profileSource))?Optional.empty():Optional.of(document(row));}
    /** 读取必需人员，维持原NOT_FOUND语义。 */
    public RecordDocument getUser(String id){return findUser(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}

    /**
     * 撤销审计允许读取已停用或墓碑主体的本地已同步名称，不恢复其目录资格。
     */
    public String auditSubjectName(String type, String id) {
        checkId(id);
        if ("USER".equals(type)) {
            UserRow row = mapper.findUser(id);
            return row == null || (row.profileSyncedAt == null && !"AUTH_CONNECTOR".equals(row.profileSource)) || row.displayName == null ? "" : row.displayName;
        }
        OrganizationRow row = mapper.findOrganization(id);
        return row == null || row.syncedAt == null || row.name == null ? "" : row.name;
    }
    /** 查询有效人员，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listUsers() {
        return mapper.listUsers().stream().map(this::document).toList();}
    /** 按文本、组织有效子树、角色和启停状态读取人员，SQL分页后才装配当前页。 */
    public List<RecordDocument> queryUsers(IdentityListFilter filter,PageRequest page){return mapper.queryUsers(filter,page).stream().map(this::document).toList();}
    /** 统计与人员列表相同条件的有效人员总数，多角色/组织不重复计数。 */
    public long countUsers(IdentityListFilter filter){return mapper.countUsers(filter);}
    /** 批量读取有效人员展示名，空姓名保留，null姓名按原作者展示规则回退ID。 */
    public Map<String,String> userNamesByIds(List<String> ids){
        ids.forEach(this::checkId);if(ids.isEmpty())return Map.of();
        Map<String,String> result=new HashMap<>();for(UserRow row:mapper.userNamesByIds(ids))result.put(row.id,row.displayName==null?row.id:row.displayName);return result;
    }
    /** 创建人员；参数保持既有聚合接口契约。 */
    public RecordDocument createUser(String id,String ownerId,String resourceId,Map<String,Object> data){return writeUser(id,ownerId,resourceId,data,true,null);}
    /** 保存人员并在同一短事务内同步多值关系。 */
    public RecordDocument saveUser(String id,String ownerId,String resourceId,Map<String,Object> data){return writeUser(id,ownerId,resourceId,data,false,null);}

    /**
     * 全量目录同步仅保存资料和关系，省略名单响应所需的权限聚合。
     */
    public void saveDirectoryUser(String id, Map<String, Object> data) {
        writeUser(id, id, null, data, false, null, false);
    }
    /** 逻辑删除人员，不删除历史关系与其他授权来源。 */
    public void deleteUser(String id){checkId(id);p.locked("user:"+id,()->{mapper.deleteUser(id);return null;});}
    private RecordDocument writeUser(String id,String ownerId,String resourceId,Map<String, Object> data, boolean create, LegacyRecord source) {
        return writeUser(id, ownerId, resourceId, data, create, source, true);
    }

    private RecordDocument writeUser(String id, String ownerId, String resourceId, Map<String, Object> data,
                                     boolean create, LegacyRecord source, boolean loadView) {
        checkId(id);
        if (data.containsKey("source") || data.containsKey("identitySource") || data.containsKey("sourcePresent") || data.containsKey("lastVerifiedAt"))
            throw new ApiException(400, "IDENTITY_SOURCE_UNSUPPORTED", "不接受旧身份来源与验证字段");
        if (data.containsKey("orgIds") && data.get("orgIds") == null)throw new ApiException(400,"VALIDATION_FAILED","orgIds 必须为数组，不能为 null");
        return p.locked("user:" + id, () -> {
            UserRow old = loadView ? mapper.findUser(id) : mapper.findUserProfile(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))
                throw new ApiException(409, "DELETED_RECORD", "已删除记录不可隐式恢复");
            UserRow row = old == null ? new UserRow() : p.convert(old, UserRow.class);
            row.id = id;
            if (old != null) {
                row.profileSyncedAt=old.profileSyncedAt;row.membershipSyncedAt=old.membershipSyncedAt;}
            if(source!=null)p.initialize(row, source);
            else if (old == null) p.initialize(row);
            else p.updated(row, old);
            if(data.containsKey("profileSource"))row.profileSource=Values.text(data,"profileSource");
            else if(old==null)row.profileSource="USERHUB";
            if(data.containsKey("lastLoginConnectorCode"))row.lastLoginConnectorCode=Values.text(data,"lastLoginConnectorCode");
            if(data.containsKey("lastLoginEntryCode"))row.lastLoginEntryCode=Values.text(data,"lastLoginEntryCode");
            if(data.containsKey("lastLoginAt"))row.lastLoginAt=p.timestamp(Values.text(data,"lastLoginAt"));
            if (data.containsKey("name") || old == null
                    || (!loadView && old.profileSyncedAt == null && !"AUTH_CONNECTOR".equals(old.profileSource))) {
                row.displayName = Values.text(data, "name", loadView ? id : Values.text(data, "userName", id));
            }
            if (data.containsKey("enabled")) row.enabled = Values.bool(data, "enabled", false);
            if (data.containsKey("userName")) row.userName = Values.text(data, "userName", null);
            if (data.containsKey("workNo")) row.workNo = Values.text(data, "workNo", null);
            if (data.containsKey("phone")) row.phone = Values.text(data, "phone", null);
            if (data.containsKey("email")) row.email = Values.text(data, "email", null);
            if (data.containsKey("telPhone")) row.telPhone = Values.text(data, "telPhone", null);
            if (data.containsKey("sex")) row.sex = Values.text(data, "sex", null);
            if (data.containsKey("state")) row.state = Values.text(data, "state", null);
            if (data.containsKey("deleted"))
                row.deleted = data.get("deleted") == null ? null : Math.toIntExact(Values.number(data, "deleted", 0));
            if (data.containsKey("companyIds")) row.companyIds = Values.text(data, "companyIds", null);
            if (data.containsKey("companyNames")) row.companyNames = Values.text(data, "companyNames", null);
            if (data.containsKey("positionIds")) row.positionIds = Values.text(data, "positionIds", null);
            if (data.containsKey("positionNames")) row.positionNames = Values.text(data, "positionNames", null);
            if (data.containsKey("profileSyncedAt"))
                row.profileSyncedAt = p.timestamp(Values.text(data, "profileSyncedAt"));
            if (data.containsKey("membershipSyncedAt")) row.membershipSyncedAt=p.timestamp(Values.text(data,"membershipSyncedAt"));
            if(source==null)ensurePrincipal(id,"USER");else importPrincipal(id,"USER",source);
            if(source!=null)metadata(source,row.id,null);
            if(old==null)mapper.insertUser(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");
                p.changed(mapper.updateUser(row, old.version));
            }
            if (data.containsKey("orgIds")) {
                mapper.clearUserOrgs(id, row.updatedAt);
                int ordinalUserOrg = 0;
                for (String value : new LinkedHashSet<>(Values.strings(data, "orgIds"))) {
                    UserOrgRow relation = new UserOrgRow();
                    relation.userId = id;
                    relation.orgId = value;
                    relation.ordinal = ordinalUserOrg++;
                    relation.version = source == null ? 1 : source.version();
                    relation.statusCd = row.statusCd;
                    relation.createdAt = source == null ? row.updatedAt : row.createdAt;
                    relation.updatedAt = row.updatedAt;
                    if (mapper.restoreUserOrg(relation)==0)mapper.insertUserOrg(relation);}
            }
            return loadView ? document(mapper.findUser(id)) : null;
        });
    }
    private RecordDocument document(UserRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id", row.id);
        data.put("name",row.displayName);
        data.put("displayName", row.displayName);
        data.put("profileSource",row.profileSource);
        data.put("lastLoginConnectorCode",row.lastLoginConnectorCode);
        data.put("lastLoginEntryCode",row.lastLoginEntryCode);
        data.put("lastLoginAt",p.instant(row.lastLoginAt));
        data.put("externalAuthAvailable",row.externalAuthAvailable);
        data.put("enabled", row.enabled);
        data.put("userName", row.userName);
        data.put("workNo", row.workNo);
        data.put("phone", row.phone);
        data.put("email", row.email);
        data.put("telPhone", row.telPhone);
        data.put("sex", row.sex);
        data.put("state", row.state);
        data.put("deleted", row.deleted);
        data.put("companyIds", row.companyIds);
        data.put("companyNames", row.companyNames);
        data.put("positionIds", row.positionIds);
        data.put("positionNames", row.positionNames);
        data.put("profileSyncedAt", p.instant(row.profileSyncedAt));
        data.put("membershipSyncedAt",p.instant(row.membershipSyncedAt));
        data.put("orgIds",p.list(row.orgIdsJson).stream().map(String.class::cast).toList());
        data.put("roles",p.list(row.rolesJson).stream().map(String.class::cast).toList());
        data.put("capabilities",p.list(row.capabilitiesJson).stream().map(String.class::cast).toList());
        Map<String,String> names=new LinkedHashMap<>();for(Object value:p.list(row.roleNamesJson)){Map<String,Object> role=p.map(value);names.put(Values.text(role,"code"),Values.text(role,"name"));}data.put("roleNames",names);data.put("platformAdmin",row.platformAdmin);
        return p.document("user",row,row.id,null,data);
    }
    /** 读取有效登录会话；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findLoginSession(String id){checkId(id);LoginSessionRow row=mapper.findLoginSession(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 读取必需登录会话，维持原NOT_FOUND语义。 */
    public RecordDocument getLoginSession(String id){return findLoginSession(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效登录会话，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listLoginSessions(){return mapper.listLoginSessions().stream().map(this::document).toList();}
    /** 创建登录会话；参数保持既有聚合接口契约。 */
    public RecordDocument createLoginSession(String id,String ownerId,String resourceId,Map<String,Object> data){return writeLoginSession(id,ownerId,resourceId,data,true,null);}
    /** 保存登录会话并在同一短事务内同步多值关系。 */
    public RecordDocument saveLoginSession(String id,String ownerId,String resourceId,Map<String,Object> data){return writeLoginSession(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除登录会话，不删除历史关系与其他授权来源。 */
    public void deleteLoginSession(String id){checkId(id);p.locked("login-session:"+id,()->{mapper.deleteLoginSession(id);return null;});}
    private RecordDocument writeLoginSession(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("login-session:"+id,()->{
            LoginSessionRow old=mapper.findLoginSession(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            LoginSessionRow row=new LoginSessionRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.userId=Values.text(data,"userId",ownerId);
            row.authConnectorId=Values.text(data,"authConnectorId",null);
            row.authEntryId=Values.text(data,"authEntryId",null);
            row.externalIdentityId=Values.text(data,"externalIdentityId",null);
            row.sessionKind=Values.text(data,"kind","BROWSER");
            row.name=data.containsKey("name")?Values.text(data,"name"):null;
            row.expiresAt=p.timestamp(Values.text(data,"expiresAt"));
            if(source!=null)metadata(source,row.userId,null);
            if(old==null)mapper.insertLoginSession(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateLoginSession(row,old.version));}
            return document(row);
        });
    }
    private RecordDocument document(LoginSessionRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("userId",row.userId);
        data.put("kind",row.sessionKind);
        data.put("authConnectorId",row.authConnectorId);
        data.put("authEntryId",row.authEntryId);
        data.put("externalIdentityId",row.externalIdentityId);
        data.put("authSourceEnabled",row.authSourceEnabled);
        data.put("expiresAt",p.instant(row.expiresAt));
        if(row.name!=null)data.put("name",row.name);
        return p.document("login-session",row,row.userId,null,data);
    }
    /** 声明本领域支持的旧实体类别，仅供离线导入分流。 */
    @Override public Set<String> kinds(){return Set.of("organization","user","login-session");}
    /** 显式导入各类实体，保留源ID、版本、时间、墓碑并展开关系。 */
    @Override public void importRecord(LegacyRecord source) {
        switch (source.kind()) {
            case "organization" -> {
                coverage(source, Set.of("id", "name", "parentId", "type", "code", "companyId", "companyName", "parentName", "description", "fullName", "state", "level", "isLeaf", "deleted", "enabled", "directoryPresent", "syncedAt", "syncBatch"));
                writeOrganization(source.id(), source.ownerId(), source.resourceId(), source.data(), true, source);
            }
            case "user" -> {
                coverage(source, Set.of("id", "name", "enabled", "orgIds", "userName", "workNo", "phone", "email", "telPhone", "sex", "state", "deleted", "companyIds", "companyNames", "positionIds", "positionNames", "profileSyncedAt", "membershipSyncedAt"));
                writeUser(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            case "login-session" -> {coverage(source,Set.of("userId","kind","expiresAt","name"));writeLoginSession(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            default -> throw new ApiException(400,"MIGRATION_KIND_UNSUPPORTED","领域不支持该源类别");
        }
    }
    private void metadata(LegacyRecord source,String ownerId,String resourceId){
        // 旧源的NULL与空串都表示无引用；仅核对时归一化，不改源记录、业务数据或迁移摘要。
        if(!Objects.equals(emptyReference(source.ownerId()),emptyReference(ownerId))||!Objects.equals(emptyReference(source.resourceId()),emptyReference(resourceId)))throw new ApiException(409,"MIGRATION_METADATA_UNMAPPED","源owner/resource与领域列不一致："+source.kind()+"/"+source.id());
        if(source.data().containsKey("id")&&!Objects.equals(source.id(),Values.text(source.data(),"id")))throw new ApiException(409,"MIGRATION_ID_CONFLICT","源聚合ID与记录ID不一致："+source.kind()+"/"+source.id());
    }
    // 非空引用不trim、不改写，仍与领域引用严格相等。
    private String emptyReference(String value){return value==null||value.isEmpty()?null:value;}
    private void coverage(LegacyRecord source,Set<String> keys){Set<String> unknown=new LinkedHashSet<>(source.data().keySet());unknown.removeAll(keys);if(!unknown.isEmpty())throw new ApiException(409,"MIGRATION_FIELD_UNMAPPED","未映射源字段："+source.kind()+"/"+source.id()+" "+unknown);}
    private void checkId(String id){if(id==null||id.isBlank()||id.length()>240)throw new ApiException(400,"VALIDATION_FAILED","存储标识无效");}
    private String nullable(String value){return value==null||value.isBlank()?null:value;}
    private String text(String value){return value==null?"":value;}
}
