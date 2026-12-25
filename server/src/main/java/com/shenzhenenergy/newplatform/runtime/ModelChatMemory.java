package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import io.agentscope.core.message.*;
import io.agentscope.core.state.AgentState;
import java.util.*;
import org.springframework.stereotype.Component;

/** 普通模型聊天共用原生会话状态，专属 Agent、流程节点和子 Agent 不进入此命名空间。 */
@Component
public final class ModelChatMemory {
    /** 稳定 Agent 标识同时保证原生 SESSION 文件命名空间不随所选模型变化。 */
    static final String AGENT_ID="platform-model-chat";
    /** AgentScope 2.0.4 ReActAgent 的原生单值状态键。 */
    static final String STATE_KEY="agent_state";
    private final RuntimeData records;private final PgAgentStateStore states;private final ChatHistoryService history;
    /** 使用已有原生 Store 与本人历史，不引入第二套模型记忆循环。 */
    public ModelChatMemory(RuntimeData records,PgAgentStateStore states,ChatHistoryService history){this.records=records;this.states=states;this.history=history;}

    /** 模型入口的命名空间只依赖平台会话，用户仍由原生 userId 维度隔离。 */
    static String session(String session){return "model-chat:"+session;}

    /** 新命名空间首次使用时从当前轮之前的真实 MODEL 消息恢复，已有共享状态不重写。 */
    public void initialize(String owner,String session,String currentRun){
        String namespace=session(session);
        if(states.get(owner,namespace,STATE_KEY,AgentState.class).isPresent())return;
        List<com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatRunRow> prior=new ArrayList<>();
        // 先截断当前受理轮，排队中的未来输入不会被提前注入上下文。
        for(var run:records.chatRuns(owner,session)){if(currentRun.equals(run.id))break;if("MODEL".equals(run.resourceType))prior.add(run);}
        Set<String> ids=new HashSet<>();prior.forEach(run->ids.add(run.id));
        List<Msg> context=new ArrayList<>();
        for(Map<String,Object> row:history.messages(owner,session,prior)){
            if(!ids.contains(UsageService.text(row,"runId")))continue;
            String role=UsageService.text(row,"role"),text=UsageService.text(row,"content");
            if(text.isEmpty()||!("user".equalsIgnoreCase(role)||"assistant".equalsIgnoreCase(role)))continue;
            // 历史仅恢复确实保存的正文，不重新读取附件或猜测已经丢失的材料。
            context.add(Msg.builder().id(UsageService.text(row,"id")).name("user".equalsIgnoreCase(role)?"user":"assistant")
                    .role("user".equalsIgnoreCase(role)?MsgRole.USER:MsgRole.ASSISTANT).textContent(text).build());
        }
        states.saveIfVersion(owner,namespace,STATE_KEY,AgentState.builder().userId(owner).sessionId(namespace).context(context).build(),0);
    }
}
