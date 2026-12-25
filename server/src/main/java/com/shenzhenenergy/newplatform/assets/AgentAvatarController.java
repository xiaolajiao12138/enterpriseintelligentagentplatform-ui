package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.identity.IdentityService;
import jakarta.validation.constraints.Min;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ResourceHttpMessageWriter;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;

/** 根据智能体权限展示精确版本头像，不放宽通用文件预览或下载入口。 */
@Validated
@RestController
@RequestMapping("/api/agents")
public class AgentAvatarController {
    private final AgentAvatarService avatars;
    private final IdentityService identities;

    /** 复用服务端身份和独立头像服务。 */
    public AgentAvatarController(AgentAvatarService avatars, IdentityService identities) {
        this.avatars = avatars; this.identities = identities;
    }

    /** 0 读取维护草稿，正数读取对应发布快照，文件响应结束或取消后释放读取句柄。 */
    @GetMapping("/{id}/avatar")
    public Mono<Void> avatar(@PathVariable String id, @RequestParam(defaultValue = "0") @Min(0) long publishedVersion,
                             ServerWebExchange exchange) {
        return Mono.usingWhen(Mono.fromCallable(() -> avatars.open(identities.require(exchange), id, publishedVersion))
                        .subscribeOn(Schedulers.boundedElastic()), source -> {
                    HttpHeaders headers = exchange.getResponse().getHeaders();
                    headers.setContentType(MediaType.parseMediaType(source.mimeType()));
                    headers.setCacheControl("private, no-store");
                    headers.set("X-Content-Type-Options", "nosniff");
                    headers.set("Content-Security-Policy", "sandbox; default-src 'none'");
                    Resource file = new FileSystemResource(source.file().path());
                    return new ResourceHttpMessageWriter().write(Mono.just(file), null, ResolvableType.forClass(Resource.class),
                            headers.getContentType(), exchange.getRequest(), exchange.getResponse(), Map.of());
                }, AgentAvatarController::release, (source, failure) -> release(source), AgentAvatarController::release)
                .doOnDiscard(AgentAvatarService.AvatarSource.class, AgentAvatarService.AvatarSource::close);
    }

    private static Mono<Void> release(AgentAvatarService.AvatarSource source) {
        return Mono.fromRunnable(source::close).subscribeOn(Schedulers.boundedElastic()).then();
    }
}
