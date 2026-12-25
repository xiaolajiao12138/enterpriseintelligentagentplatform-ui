package com.shenzhenenergy.newplatform.identity;

import java.util.List;
import java.util.Map;

/**
 * 服务端装配真实人员资料及平台资格；角色名称与编码均不表示管理员身份。
 */
public record Actor(String userId,String displayName,List<String> orgIds,List<String> roles,
                    List<String> capabilities,boolean platformAdmin,Map<String,String> roleNames,
                    String apiKeyId,String requestId) {
    public Actor(String userId,String displayName,List<String> orgIds,List<String> roles){this(userId,displayName,orgIds,roles,List.of(),false,Map.of(),"","");}
    public Actor(String userId,String displayName,List<String> orgIds,List<String> roles,String apiKeyId,String requestId){this(userId,displayName,orgIds,roles,List.of(),false,Map.of(),apiKeyId,requestId);}
    public Actor {orgIds=List.copyOf(orgIds);roles=List.copyOf(roles);capabilities=List.copyOf(capabilities);roleNames=Map.copyOf(roleNames);apiKeyId=apiKeyId==null?"":apiKeyId;requestId=requestId==null?"":requestId;}
    public boolean admin(){return !apiKey()&&platformAdmin;}
    public boolean capable(String capability){return !apiKey()&&(admin()||capabilities.contains(capability));}
    public boolean apiKey(){return userId.startsWith("api-key:");}
    public Actor withRequest(String id){return new Actor(userId,displayName,orgIds,roles,capabilities,platformAdmin,roleNames,apiKeyId,id);}
}
