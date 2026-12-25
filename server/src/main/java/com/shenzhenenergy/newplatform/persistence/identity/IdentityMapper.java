package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.core.PageRequest;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** identity领域固定实体SQL接口。 */
@Mapper
public interface IdentityMapper {
    /** 按ID读取主体，含迁移墓碑。 */
    PrincipalRow findPrincipal(@Param("id") String id);
    /** 查询有效主体。 */
    List<PrincipalRow> listPrincipals();
    /** 插入已拆列的主体。 */
    int insertPrincipal(@Param("row") PrincipalRow row);
    /** 乐观锁更新主体。 */
    int updatePrincipal(@Param("row") PrincipalRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除主体。 */
    int deletePrincipal(@Param("id") String id);
    /** 按ID读取组织，含迁移墓碑。 */
    OrganizationRow findOrganization(@Param("id") String id);
    /** 查询有效组织。 */
    List<OrganizationRow> listOrganizations();

    /**
     * 按直属层或文本查询组织，始终使用数据库分页。
     */
    List<OrganizationRow> queryOrganizations(@Param("filter") OrganizationListFilter filter, @Param("page") PageRequest page);
    /** 统计满足filter的有效组织数。 */
    long countOrganizations(@Param("filter") OrganizationListFilter filter);

    /**
     * 仅批量读取指定ID的有效组织，附带直属子节点标记与祖先路径。
     */
    List<OrganizationRow> organizationsByIds(@Param("ids") List<String> ids);

    /**
     * 一次查询有效本级及有效后代ID；失效节点阻断该分支。
     */
    List<String> organizationSubtreeIds(@Param("orgId") String orgId);
    /** 插入已拆列的组织。 */
    int insertOrganization(@Param("row") OrganizationRow row);
    /** 乐观锁更新组织。 */
    int updateOrganization(@Param("row") OrganizationRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除组织。 */
    int deleteOrganization(@Param("id") String id);

    /**
     * 完整目录批次提交时，将本批未返回的已同步组织标记为缺席。
     */
    int markMissingOrganizations(@Param("batchId") String batchId);
    /** 按ID读取人员，含迁移墓碑。 */
    UserRow findUser(@Param("id") String id);

    UserRow findUserProfile(@Param("id") String id);

    List<String> deletedDirectoryUsers(@Param("ids") List<String> ids);

    List<String> deletedDirectoryBranches(@Param("ids") List<String> ids);

    /**
     * 查询有效人员。
     */
    List<UserRow> listUsers();

    /** 按filter查询人员，组织匹配有效本级与全部有效下级，page为空时不限制条数。 */
    List<UserRow> queryUsers(@Param("filter") IdentityListFilter filter,@Param("page") PageRequest page);
    /** 按相同filter统计人员，多组织和角色使用EXISTS避免重复。 */
    long countUsers(@Param("filter") IdentityListFilter filter);
    /** 目录作者展示只读姓名列，避免重复装配组织与角色。 */
    List<UserRow> userNamesByIds(@Param("ids") List<String> ids);
    /** 插入已拆列的人员。 */
    int insertUser(@Param("row") UserRow row);
    /** 乐观锁更新人员。 */
    int updateUser(@Param("row") UserRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除人员。 */
    int deleteUser(@Param("id") String id);
    /** 按ID读取登录会话，含迁移墓碑。 */
    LoginSessionRow findLoginSession(@Param("id") String id);
    /** 查询有效登录会话。 */
    List<LoginSessionRow> listLoginSessions();
    /** 插入已拆列的登录会话。 */
    int insertLoginSession(@Param("row") LoginSessionRow row);
    /** 乐观锁更新登录会话。 */
    int updateLoginSession(@Param("row") LoginSessionRow row,@Param("expectedVersion") long expectedVersion);
    /** 逻辑删除登录会话。 */
    int deleteLoginSession(@Param("id") String id);
    /** 查询有效人员组织成员。 */
    List<UserOrgRow> listUserOrgs(@Param("id") String id);
    /** 保留墓碑地移除旧人员组织成员。 */
    int clearUserOrgs(@Param("id") String id,@Param("at") java.sql.Timestamp at);
    /** 恢复显式重新添加的人员组织成员。 */
    int restoreUserOrg(@Param("row") UserOrgRow row);
    /** 仅不存在时插入人员组织成员。 */
    int insertUserOrg(@Param("row") UserOrgRow row);
}
