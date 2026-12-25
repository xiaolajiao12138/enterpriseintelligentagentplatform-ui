package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.identity.IdentityService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 智能体编辑器的一次性提示词优化入口。
 */
@RestController
@RequestMapping("/api/agents")
public final class AgentPromptController {
    private final AgentPromptService prompts;
    private final IdentityService identity;

    public AgentPromptController(AgentPromptService prompts, IdentityService identity) {
        this.prompts = prompts;
        this.identity = identity;
    }

    @PostMapping("/optimize-prompt")
    public Mono<Map<String, String>> optimize(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        return prompts.optimize(identity.require(exchange), body);
    }
}
