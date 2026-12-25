package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.core.PageRequest;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.sql.Timestamp;
import java.util.List;

/** 认证配置、命名空间映射与审计的固定SQL入口。 */
@Mapper
public interface ExternalAuthMapper {
    BusinessSystemRow findBusinessSystem(@Param("id") String id);

    List<BusinessSystemRow> businessSystems();

    ExternalOrgRow rootOrganization(@Param("connectorId") String connectorId, @Param("rootId") String rootId);

    List<com.shenzhenenergy.newplatform.persistence.identity.OrganizationRow> rootOrganizations(@Param("q") String q, @Param("page") PageRequest page);

    long countRootOrganizations(@Param("q") String q);
    AuthConnectorRow findAuthConnector(@Param("id") String id);
    int insertAuthConnector(@Param("row") AuthConnectorRow row);
    int updateAuthConnector(@Param("row") AuthConnectorRow row, @Param("expectedVersion") long expectedVersion);
    AuthEntryRow findAuthEntry(@Param("id") String id);
    int insertAuthEntry(@Param("row") AuthEntryRow row);
    int updateAuthEntry(@Param("row") AuthEntryRow row, @Param("expectedVersion") long expectedVersion);
    ExternalIdentityRow findExternalIdentity(@Param("id") String id);
    int insertExternalIdentity(@Param("row") ExternalIdentityRow row);
    int updateExternalIdentity(@Param("row") ExternalIdentityRow row, @Param("expectedVersion") long expectedVersion);

    List<InvestmentIdentityBinding.Candidate> investmentBindingCandidates(@Param("connectorId") String connectorId,
                                                                          @Param("bindings") List<InvestmentIdentityBinding> bindings);

    int insertPreboundIdentities(@Param("rows") List<ExternalIdentityRow> rows);
    ExternalOrgRow findExternalOrg(@Param("id") String id);
    int insertExternalOrg(@Param("row") ExternalOrgRow row);
    int updateExternalOrg(@Param("row") ExternalOrgRow row, @Param("expectedVersion") long expectedVersion);
    int insertAuthLoginEvent(@Param("row") AuthLoginEventRow row);
    int insertAuthConfigEvent(@Param("row") AuthConfigEventRow row);
    List<AuthConnectorRow> connectors(@Param("q") String q, @Param("page") PageRequest page);
    long countConnectors(@Param("q") String q);
    List<AuthEntryRow> entries(@Param("connectorId") String connectorId, @Param("page") PageRequest page);
    long countEntries(@Param("connectorId") String connectorId);
    ExternalIdentityRow identity(@Param("connectorId") String connectorId, @Param("subjectId") String subjectId);
    ExternalOrgRow organization(@Param("connectorId") String connectorId, @Param("orgId") String orgId);
    long rootBindings(@Param("rootId") String rootId, @Param("excludeId") String excludeId);
    long organizationMappings(@Param("connectorId") String connectorId);
    int claimTicket(@Param("connectorId") String connectorId, @Param("digest") String digest, @Param("expiresAt") Timestamp expiresAt);
    List<AuthLoginEventRow> loginEvents(@Param("connectorId") String connectorId, @Param("outcome") String outcome, @Param("page") PageRequest page);
    long countLoginEvents(@Param("connectorId") String connectorId, @Param("outcome") String outcome);
    List<AuthConfigEventRow> configEvents(@Param("page") PageRequest page);
    long countConfigEvents();
}
