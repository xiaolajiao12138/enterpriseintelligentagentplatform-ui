package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 外部认证类型数据与本地短事务，不在事务内请求业务系统。 */
@Component
public class ExternalAuthData {
    private final ExternalAuthMapper mapper;
    private final PersistenceSupport p;
    public ExternalAuthData(ExternalAuthMapper mapper, PersistenceSupport p) { this.mapper=mapper; this.p=p; }
    public <T> T locked(String key, Supplier<T> work) { return p.locked("external-auth:"+key,work); }
    public AuthConnectorRow connector(String id) { return mapper.findAuthConnector(id); }

    public BusinessSystemRow businessSystem(String id) {
        return mapper.findBusinessSystem(id);
    }

    public java.util.List<Map<String, Object>> businessSystems() {
        return mapper.businessSystems().stream().map(p::map).toList();
    }

    public ExternalOrgRow rootOrganization(String connectorId, String rootId) {
        return mapper.rootOrganization(connectorId, rootId);
    }

    public PageResult<Map<String, Object>> rootOrganizations(String q, PageRequest page) {
        return PageResult.of(page, mapper.rootOrganizations(q, page).stream().map(row -> Map.<String, Object>of("id", row.id, "name", row.name)).toList(), mapper.countRootOrganizations(q));
    }
    public AuthEntryRow entry(String id) { return mapper.findAuthEntry(id); }
    public ExternalIdentityRow identity(String connectorId,String subjectId) { return mapper.identity(connectorId,subjectId); }
    public ExternalIdentityRow identityById(String id) { return mapper.findExternalIdentity(id); }
    public ExternalOrgRow organization(String connectorId,String orgId) { return mapper.organization(connectorId,orgId); }
    public long rootBindings(String rootId,String excludeId) { return mapper.rootBindings(rootId,excludeId); }
    public long organizationMappings(String id) { return mapper.organizationMappings(id); }
    public Map<String,Object> object(String json) { return p.object(json); }
    public java.util.List<Object> list(String json) { return p.list(json); }
    public String json(Object value) { return p.json(value); }
    public Map<String,Object> connectorView(AuthConnectorRow row) {
        return p.map(row);
    }
    public Map<String,Object> entryView(AuthEntryRow row) {
        Map<String,Object> view=new LinkedHashMap<>(p.map(row));
        view.put("targetAllowlist",p.list(row.targetAllowlistJson)); view.remove("targetAllowlistJson");
        return view;
    }
    public PageResult<Map<String,Object>> connectors(String q,PageRequest page) {
        return PageResult.of(page,mapper.connectors(q,page).stream().map(this::connectorView).toList(),mapper.countConnectors(q));
    }
    public PageResult<Map<String,Object>> entries(String connectorId,PageRequest page) {
        return PageResult.of(page,mapper.entries(connectorId,page).stream().map(this::entryView).toList(),mapper.countEntries(connectorId));
    }
    public PageResult<Map<String,Object>> loginEvents(String connectorId,String outcome,PageRequest page) {
        return PageResult.of(page,mapper.loginEvents(connectorId,outcome,page).stream().map(p::map).toList(),mapper.countLoginEvents(connectorId,outcome));
    }
    public PageResult<Map<String,Object>> configEvents(PageRequest page) {
        return PageResult.of(page,mapper.configEvents(page).stream().map(row->{
            Map<String,Object> view=new LinkedHashMap<>(p.map(row));
            view.put("before",p.object(row.beforeJson));view.put("after",p.object(row.afterJson));
            view.remove("beforeJson");view.remove("afterJson");return view;
        }).toList(),mapper.countConfigEvents());
    }
    public void saveConnector(AuthConnectorRow row,AuthConnectorRow old,String actorId) {
        prepare(row,old);
        if(old==null)mapper.insertAuthConnector(row); else p.changed(mapper.updateAuthConnector(row,old.version));
        configEvent(actorId,"CONNECTOR",row.id,old==null?Map.of():connectorView(old),connectorView(row));
    }
    public void saveEntry(AuthEntryRow row,AuthEntryRow old,String actorId) {
        prepare(row,old);
        if(old==null)mapper.insertAuthEntry(row); else p.changed(mapper.updateAuthEntry(row,old.version));
        configEvent(actorId,"ENTRY",row.id,old==null?Map.of():entryView(old),entryView(row));
    }
    public void saveIdentity(ExternalIdentityRow row,ExternalIdentityRow old) {
        prepare(row,old);if(old==null)mapper.insertExternalIdentity(row);else p.changed(mapper.updateExternalIdentity(row,old.version));
    }

    public List<InvestmentIdentityBinding.Candidate> investmentBindingCandidates(String connectorId, List<InvestmentIdentityBinding> bindings) {
        return mapper.investmentBindingCandidates(connectorId, bindings);
    }

    public void insertPreboundIdentities(List<ExternalIdentityRow> rows) {
        if (rows.isEmpty()) return;
        rows.forEach(p::initialize);
        if (mapper.insertPreboundIdentities(rows) != rows.size()) {
            throw new ApiException(409, "VERSION_CONFLICT", "投资身份绑定数量发生变化，请重新提交");
        }
    }
    public void saveOrganization(ExternalOrgRow row) { p.initialize(row);mapper.insertExternalOrg(row); }
    public void claimTicket(String connectorId,String digest,Instant expiresAt) {
        if(mapper.claimTicket(connectorId,digest,Timestamp.from(expiresAt))!=1)
            throw new ApiException(401,"AUTH_TICKET_REPLAYED","登录票据已使用，请从业务系统重新进入");
    }
    public void loginEvent(AuthLoginEventRow row) { row.id=Values.id();p.initialize(row);mapper.insertAuthLoginEvent(row); }
    private void prepare(DomainRow row,DomainRow old) { if(old==null)p.initialize(row);else p.updated(row,old); }
    private void configEvent(String actorId,String type,String id,Map<String,Object> before,Map<String,Object> after) {
        AuthConfigEventRow row=new AuthConfigEventRow();row.id=Values.id();p.initialize(row);
        row.actorId=actorId;row.entityType=type;row.entityId=id;row.beforeJson=p.json(before);row.afterJson=p.json(after);
        mapper.insertAuthConfigEvent(row);
    }
}
