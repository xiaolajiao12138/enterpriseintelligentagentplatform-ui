package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.runtime.SessionShareMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.SessionShareRows.ShareRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 会话目录及分享快照服务，不承担模型执行、工具详情或附件授权。 */
@Service
public final class SessionCatalogService {
    private final RuntimeData runtime;
    private final SessionShareMapper shares;
    private final PersistenceSupport support;
    private final AccessService access;
    private final ManagementAudit managementAudit;

    /**
     * 复用本人归属校验、领域事务锁与管理审计，SQL 仅由专用 Mapper 执行。
     */
    public SessionCatalogService(RuntimeData runtime,SessionShareMapper shares,PersistenceSupport support,
                                 AccessService access, ManagementAudit managementAudit) {
        this.runtime = runtime;
        this.shares = shares;
        this.support = support;
        this.access = access;
        this.managementAudit = managementAudit;}

    /** 会话目录仅返回稳定元信息，聊天日期由前端根据已有 Run 时间计算。 */
    public record SessionView(String id,String title,String agentId,String createdAt,boolean pinned){}
    /** 新建分享返回相对页面地址，服务端不拼接客户端提供的域名。 */
    public record ShareLink(String id,String sessionId,String title,String createdAt,String url){}
    /** 分享逐条消息仅有角色、文本与原消息时间。 */
    public record SharedMessage(String role,String content,String createdAt){}
    /** 已登录链接持有者可读的冻结投影，不包含源会话标识、工具或文件授权。 */
    public record ShareView(String id,String title,String createdAt,List<SharedMessage> messages){}
    /** 撤销结果保留分享标识，不恢复已撤销令牌。 */
    public record RevokedShare(String id,boolean revoked){}

    /** 按本人会话 ID 局部修改标题或置顶，省略值保留原字段且不修改聊天时间。 */
    public SessionView update(Actor actor,String id,String title,Boolean pinned) {
        return managementAudit.record(actor, "SESSION_METADATA_UPDATED", "SESSION", id, () -> {
            owned(actor, id);
            return runtime.locked(sessionKey(id), () -> {
                RecordDocument previous = owned(actor, id);
                Map<String, Object> data = new LinkedHashMap<>(previous.data());
                if (title != null) data.put("title", title);
                if (pinned != null) data.put("pinned", pinned);
                RecordDocument saved = title == null && pinned == null ? previous : runtime.saveSession(id, previous.ownerId(), previous.resourceId(), data);
                return view(saved);
            });
        });
    }

    /** 串行冻结本人会话文本；撤销旧分享与保存新快照在同一短事务内完成。 */
    public ShareLink createShare(Actor actor,String sessionId) {
        return managementAudit.record(actor, "SESSION_SHARE_CREATED", "SESSION", sessionId, () -> {
            owned(actor, sessionId);
            return runtime.locked(sessionKey(sessionId), () -> {
                RecordDocument session = owned(actor, sessionId);
                Timestamp now = Timestamp.from(Instant.now());
                shares.revokeMessagesBySession(sessionId, now);
                shares.revokeBySession(sessionId, now);
                ShareRow row = new ShareRow();
                row.id = Values.id();
                row.sessionId = sessionId;
                row.ownerPrincipalId = session.ownerId();
                row.title = Values.text(session.data(), "title");
                support.initialize(row);
                shares.insertShare(row);
                // 一条 INSERT SELECT 在数据库同一快照中复制纯文本，之后的对话不会进入分享。
                shares.insertSnapshotMessages(row.id, sessionId, session.ownerId(), row.createdAt);
                return new ShareLink(row.id, sessionId, row.title, support.instant(row.createdAt), "/shared/chats/" + row.id);
            });
        });
    }

    /** 持有链接的已登录身份读取冻结快照，SQL 同时核对分享与源会话均有效。 */
    public ShareView share(Actor actor,String id){
        // 登录身份来自 Controller 的 identity.require；分享本身明确授予快照阅读权限。
        if(actor==null)throw new ApiException(401,"UNAUTHENTICATED", "请先登录");
        // 分享标识本身可用于访问，审计也不向阅读者暴露源会话标识。
        return managementAudit.record(actor, "SESSION_SHARE_READ", "SESSION_SHARE", "", () -> {
            ShareRow row = shares.findSnapshot(id);
            if (row == null) throw missing();
            List<SharedMessage> messages = row.messages.stream().map(message -> new SharedMessage(message.role, message.content, support.instant(message.sentAt))).toList();
            return new ShareView(row.id, row.title, support.instant(row.createdAt), messages);
        });
    }

    /** 仅所有者撤销分享；消息和元数据一同逻辑删除，重复撤销不会恢复旧链接。 */
    public RevokedShare revokeShare(Actor actor, String id) {
        var result = managementAudit.withFailure(actor, "SESSION_SHARE_REVOKED", "SESSION", () -> {
            ShareRow found = shares.findShare(id);
            if (found == null) throw missing();
            access.requireOwner(actor, found.ownerPrincipalId);
            boolean changed = runtime.locked(sessionKey(found.sessionId), () -> {
                ShareRow current = shares.findShare(id);
                if (current == null) throw missing();
                access.requireOwner(actor, current.ownerPrincipalId);
                if (!"VALID".equals(current.statusCd)) return false;
                Timestamp now = Timestamp.from(Instant.now());
                shares.revokeMessages(id, now);
                support.changed(shares.revokeShare(id, now));
                return true;
            });
            return Map.entry(found.sessionId, changed);
        });
        if (result.getValue()) managementAudit.success(actor, "SESSION_SHARE_REVOKED", "SESSION", result.getKey());
        return new RevokedShare(id,true);
    }

    private RecordDocument owned(Actor actor,String id){RecordDocument session=runtime.getSession(id);access.requireOwner(actor,session.ownerId());return session;}
    private String sessionKey(String id){return "runtime-session:"+id;}
    private SessionView view(RecordDocument row){Map<String,Object> data=row.data();return new SessionView(row.id(),Values.text(data,"title"),Values.text(data,"agentId"),Values.text(data,"createdAt"),Values.bool(data,"pinned",false));}
    private ApiException missing(){return new ApiException(404,"NOT_FOUND","分享不存在或已失效");}
}
