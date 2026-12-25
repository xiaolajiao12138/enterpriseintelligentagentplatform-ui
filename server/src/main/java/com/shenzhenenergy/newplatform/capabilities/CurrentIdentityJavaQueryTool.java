package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import org.springframework.stereotype.Component;
import java.util.Map;

/** 返回服务端已验证的当前调用者，不采信模型参数中的用户或组织身份。 */
@Component
public class CurrentIdentityJavaQueryTool implements JavaQueryTool {
    /** 当前身份查询的固定注册名。 */
    public String handlerId(){return "current_identity";}
    /** 返回维护者选择时显示的名称。 */
    public String name(){return "当前调用者身份";}
    /** 描述真实来源，避免把服务账号或模型内容作为当前用户。 */
    public String description(){return "读取当前运行服务端已验证的用户标识、名称、组织和角色";}
    /** 当前身份无需模型参数，也不接受身份覆盖字段。 */
    public Map<String,Object> inputSchema(){return Map.of("type","object","properties",Map.of(),"additionalProperties",false);}
    /** 从scope.actor返回真实身份；arguments已由统一能力入口校验为空对象。 */
    public Map<String,Object> query(ExecutionScope scope,Map<String,Object> arguments){
        var actor=scope.actor();return Map.of("userId",actor.userId(),"displayName",actor.displayName(),"orgIds",actor.orgIds(),"roles",actor.roles());
    }
}
