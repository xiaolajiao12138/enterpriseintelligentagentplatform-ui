package com.shenzhenenergy.newplatform.persistence.role;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/** 角色、功能资格、逐包动作和分配关系的固定SQL。 */
@Mapper
public interface RoleMapper {
    RoleRow find(@Param("id") String id);
    List<RoleRow> list();
    boolean codeExists(@Param("code") String code,@Param("exceptId") String exceptId);
    int insert(@Param("row") RoleRow row);
    int update(@Param("row") RoleRow row,@Param("expectedVersion") long version);
    List<String> capabilities(@Param("id") String id);
    List<Map<String,Object>> bundles(@Param("id") String id);
    List<String> actions(@Param("roleId") String roleId,@Param("bundleId") String bundleId);
    int clearCapabilities(@Param("id") String id);
    int capability(@Param("id") String id,@Param("capability") String capability);
    int clearBundles(@Param("id") String id);
    int clearActions(@Param("id") String id);
    int bundle(@Param("id") String id,@Param("bundleId") String bundleId);
    int action(@Param("id") String id,@Param("bundleId") String bundleId,@Param("action") String action);
    List<RoleAssignmentRow> assignments(@Param("roleId") String roleId,@Param("subjectType") String subjectType,@Param("subjectId") String subjectId);
    RoleAssignmentRow assignment(@Param("id") String id);
    boolean assigned(@Param("row") RoleAssignmentRow row);

    /**
     * 引导管理员只允许首次分配；包括撤销墓碑在内的历史都算已经引导。
     */
    boolean hasAssignmentHistory(@Param("roleId") String roleId, @Param("userId") String userId);
    int assign(@Param("row") RoleAssignmentRow row);
    int revoke(@Param("id") String id);
}
