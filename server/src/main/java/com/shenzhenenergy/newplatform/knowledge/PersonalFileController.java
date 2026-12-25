package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

/** 个人虚拟目录及文件生命周期入口；用户身份统一取自服务端会话。 */
@RestController
@RequestMapping("/api")
@Validated
public class PersonalFileController {
    private final IdentityService identity;
    private final PersonalFileCatalog catalog;
    private final ManagementAudit managementAudit;
    /** 注入个人目录领域，不允许客户端指定ownerId。 */
    public PersonalFileController(IdentityService identity, PersonalFileCatalog catalog, ManagementAudit managementAudit) {
        this.identity = identity;
        this.catalog = catalog;
        this.managementAudit = managementAudit;
    }
    /** 列出本人虚拟目录，目录不映射本机路径。 */
    @GetMapping("/file-folders")
    public Mono<List<Map<String, Object>>> folders(ServerWebExchange exchange) {
        return Mono.fromCallable(() -> catalog.folders(identity.require(exchange))).subscribeOn(Schedulers.boundedElastic());
    }
    /** 新建用户显式指定的虚拟目录及父级。 */
    @PostMapping("/file-folders")
    public Mono<Map<String, Object>> create(ServerWebExchange exchange, @Valid @RequestBody FolderInput input) {
        return Mono.fromCallable(() -> {
            Actor actor = identity.require(exchange);
            return managementAudit.record(actor, "FILE_FOLDER_CREATED", "FILE_FOLDER", "", () -> catalog.createFolder(actor, input.path()),
                    result -> new OperationAudit.Target("FILE_FOLDER", String.valueOf(result.get("id")), null, null, null, null));
        }).subscribeOn(Schedulers.boundedElastic());
    }
    /** 重命名或移动目录，同步其下所有个人文件元数据。 */
    @PutMapping("/file-folders/{id}")
    public Mono<Map<String, Object>> move(ServerWebExchange exchange, @PathVariable String id, @Valid @RequestBody FolderInput input) {
        return Mono.fromCallable(() -> audited(exchange, "FILE_FOLDER_MOVED", "FILE_FOLDER", id,
                actor -> catalog.moveFolder(actor, id, input.path()))).subscribeOn(Schedulers.boundedElastic());
    }
    /** 移除目录及其下个人入口，保留有业务引用的原件。 */
    @DeleteMapping("/file-folders/{id}")
    public Mono<Map<String, Object>> removeFolder(ServerWebExchange exchange, @PathVariable String id) {
        return Mono.fromCallable(() -> audited(exchange, "FILE_FOLDER_REMOVED", "FILE_FOLDER", id,
                actor -> catalog.removeFolder(actor, id))).subscribeOn(Schedulers.boundedElastic());
    }
    /** 维护本人文件显示名和目录，下载引用ID保持稳定。 */
    @PutMapping("/files/{id}")
    public Mono<Map<String, Object>> update(ServerWebExchange exchange, @PathVariable String id, @Valid @RequestBody PlacementInput input) {
        return Mono.fromCallable(() -> audited(exchange, "FILE_METADATA_UPDATED", "FILE", id,
                actor -> catalog.update(actor, id, input.name(), input.directoryPath()))).subscribeOn(Schedulers.boundedElastic());
    }
    /** 从个人列表移除文件，响应明确说明原件是否因业务引用而保留。 */
    @DeleteMapping("/files/{id}")
    public Mono<Map<String, Object>> remove(ServerWebExchange exchange, @PathVariable String id) {
        return Mono.fromCallable(() -> audited(exchange, "FILE_REMOVED", "FILE", id,
                actor -> catalog.remove(actor, id))).subscribeOn(Schedulers.boundedElastic());
    }

    private <T> T audited(ServerWebExchange exchange, String action, String type, String id,
                          java.util.function.Function<Actor, T> work) {
        Actor actor = identity.require(exchange);
        return managementAudit.record(actor, action, type, id, () -> work.apply(actor));
    }
    /** 目录变更使用完整相对路径，不接受磁盘位置。 */
    public record FolderInput(@NotBlank String path) { }
    /** 文件入口变更仅包含显示名及虚拟父目录。 */
    public record PlacementInput(@NotBlank String name, String directoryPath) { }
}
