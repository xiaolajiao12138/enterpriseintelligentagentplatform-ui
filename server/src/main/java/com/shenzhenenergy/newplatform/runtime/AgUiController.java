package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.*;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/ag-ui")
public final class AgUiController {
    private final IdentityService identity;private final RunService runs;private final CreationService creation;
    public AgUiController(IdentityService identity,RunService runs,CreationService creation){this.identity=identity;this.runs=runs;this.creation=creation;}
    @PostMapping(value="/sessions/{id}/runs",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> start(ServerWebExchange exchange,@PathVariable String id,@RequestBody Map<String,Object> body) {
        return Mono.fromCallable(()->{
            Actor actor=identity.require(exchange);CreationProtocol.input(body);
            if(!id.equals(body.get("threadId")))throw new ApiException(422,"PROTOCOL_INVALID","threadId 与本人会话不匹配");
            var props=AgentExecution.object(body.get("forwardedProps"));
            if(!(body.get("messages") instanceof List<?> messages)||messages.isEmpty())throw new ApiException(422,"PROTOCOL_INVALID","需要本次用户正文");
            var last=AgentExecution.object(messages.getLast());if(!"user".equals(last.get("role"))||!(last.get("content") instanceof String text)||text.isBlank())throw new ApiException(422,"PROTOCOL_INVALID","末条须为非空用户文本；客户端历史和系统提示不会参与执行");
            var run=runs.startCreation(actor,id,UsageService.text(props,"resourceId"),text,UsageService.strings(props.get("attachmentIds")),UsageService.text(body,"runId"),AgentExecution.object(props.get("creationContext")));
            return Map.entry(actor,UsageService.text(run,"id"));
        }).subscribeOn(Schedulers.boundedElastic()).flatMapMany(accepted->events(accepted.getKey(),accepted.getValue(),0));
    }
    @GetMapping(value="/runs/{id}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> observe(ServerWebExchange exchange,@PathVariable String id,@RequestParam(defaultValue="0")long after) {
        return Mono.fromCallable(()->identity.require(exchange)).subscribeOn(Schedulers.boundedElastic()).flatMapMany(actor->events(actor,id,cursor(exchange,after)));
    }
    private Flux<ServerSentEvent<Map<String,Object>>> events(Actor actor,String id,long after) {
        return Mono.fromCallable(()->runs.agUiRun(actor,id)).subscribeOn(Schedulers.boundedElastic()).flatMapMany(run->runs.events(actor,id,after).map(frame->{
            if(frame.data()==null)return ServerSentEvent.<Map<String,Object>>builder().comment("keepalive").build();
            var projected=AgUiEventAdapter.project(run,creation.visibleEvent(actor,run,frame.data()));return ServerSentEvent.<Map<String,Object>>builder(projected).id(Long.toString(UsageService.num(frame.data(),"sequence",0))).event(UsageService.text(projected,"type")).build();
        }));
    }
    private static long cursor(ServerWebExchange exchange,long after){if(after<0)throw new ApiException(400,"VALIDATION_FAILED","after不能为负数");String last=exchange.getRequest().getHeaders().getFirst("Last-Event-ID");if(after>0||last==null||last.isBlank())return after;try{return Math.max(0,Long.parseLong(last));}catch(NumberFormatException error){throw new ApiException(400,"VALIDATION_FAILED","Last-Event-ID无效");}}
}
