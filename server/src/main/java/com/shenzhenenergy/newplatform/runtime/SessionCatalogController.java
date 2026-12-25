package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.concurrent.Callable;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 会话目录维护与登录后分享入口；保留可代理类供参数校验使用，数据库操作隔离到 boundedElastic。 */
@RestController
@RequestMapping("/api")
@Validated
public class SessionCatalogController {
    private final IdentityService identity;
    private final SessionCatalogService catalog;

    /** 注入现有认证服务与独立会话目录服务，不改动 Run/SSE 执行链路。 */
    public SessionCatalogController(IdentityService identity,SessionCatalogService catalog){this.identity=identity;this.catalog=catalog;}

    /** 局部维护请求：省略字段保持原值，显式 null 或空白标题属于无效输入。 */
    public static final class UpdateSessionRequest {
        @Size(max=160)
        @Pattern(regexp="(?sU).*\\S.*")
        private String title;
        private Boolean pinned;

        /** 返回可选的新标题，未提供时不修改会话名称。 */
        public String title(){return title;}
        /** 返回可选的置顶状态，false 表示明确取消置顶。 */
        public Boolean pinned(){return pinned;}
        /** 接收显式标题，拒绝 null 以免把无效输入误认为省略。 */
        @JsonSetter(value="title",nulls=Nulls.FAIL)
        public void setTitle(String title){this.title=title;}
        /** 接收显式置顶值，拒绝 null 并保留 false。 */
        @JsonSetter(value="pinned",nulls=Nulls.FAIL)
        public void setPinned(Boolean pinned){this.pinned=pinned;}
    }

    /** 分享请求只接受源会话标识，不允许客户端提供快照正文或所有者。 */
    public record CreateShareRequest(@NotBlank @Size(max=240) String sessionId){}

    /** 仅更新本人会话显式提供的标题或置顶状态，返回完整目录元信息。 */
    @PutMapping("/sessions/{id}")
    public Mono<SessionCatalogService.SessionView> update(ServerWebExchange exchange,@PathVariable String id,
            @Valid @RequestBody UpdateSessionRequest request){return io(()->catalog.update(identity.require(exchange),id,request.title(),request.pinned()));}

    /** 将本人会话当前的用户/助手文本冻结为新的只读分享，同时撤销旧链接。 */
    @PostMapping("/session-shares")
    public Mono<SessionCatalogService.ShareLink> createShare(ServerWebExchange exchange,
            @Valid @RequestBody CreateShareRequest request){return io(()->catalog.createShare(identity.require(exchange),request.sessionId()));}

    /** 登录后凭分享链接读取冻结文本，不授予源会话或附件的访问权限。 */
    @GetMapping("/session-shares/{id}")
    public Mono<SessionCatalogService.ShareView> share(ServerWebExchange exchange,@PathVariable String id){return io(()->catalog.share(identity.require(exchange),id));}

    /** 仅分享所有者可以撤销链接；源会话删除后仍允许撤销分享墓碑。 */
    @DeleteMapping("/session-shares/{id}")
    public Mono<SessionCatalogService.RevokedShare> revokeShare(ServerWebExchange exchange,@PathVariable String id){return io(()->catalog.revokeShare(identity.require(exchange),id));}

    private <T>Mono<T> io(Callable<T> work){return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());}
}
