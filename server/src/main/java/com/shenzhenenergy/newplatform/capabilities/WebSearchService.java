package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 联网搜索接收已声明的业务参数；地址、鉴权及供应商协议由已发布配置决定。 */
public final class WebSearchService {
    private static final String ALIYUN_URL="https://cloud-iqs.aliyuncs.com/search/unified";
    private static final String TAVILY_URL="https://api.tavily.com/search";
    private static final Set<String> PROVIDERS=Set.of("ALIYUN","TAVILY","CUSTOM");
    private static final Set<String> RESERVED_HEADERS=Set.of("authorization","cookie","host","content-length","connection","transfer-encoding","x-user-id","x-tenant-id","x-run-id","x-request-id","x-trace-id");
    private WebSearchService() {}

    /** 发布与执行共用校验，历史快照同样不能绕过当前连接约束。 */
    public static void validateConfig(Map<String,Object> config) {
        if(!"WEB_SEARCH".equals(config.get("kind")))throw invalid("联网搜索必须配置kind=WEB_SEARCH");
        if(!Boolean.TRUE.equals(config.get("readOnly")))throw invalid("联网搜索须明确配置readOnly=true");
        Map<String,Object> options=object(config,"body");String provider=option(options,"provider","");
        if(!PROVIDERS.contains(provider))throw invalid("联网搜索provider须为ALIYUN、TAVILY或CUSTOM");
        CapabilitySupport.httpUri(url(config,provider));CapabilitySupport.seconds(config);
        int max=integer(options,"maxResults",5,1,50);
        if("TAVILY".equals(provider)&&max>20)throw invalid("Tavily最多返回20条结果");
        String method=option(config,"method","CUSTOM".equals(provider)?"GET":"POST");
        if(!Set.of("GET","POST").contains(method)||(!"CUSTOM".equals(provider)&&!"POST".equals(method)))throw invalid("联网搜索自定义接口仅支持GET/POST，预置接口仅支持POST");
        String reference=option(config,"credentialRef","");
        if(!reference.isEmpty()&&!reference.matches("DB:[A-Za-z0-9_.-]{1,120}"))throw invalid("联网搜索凭证引用须使用DB:名称");
        if(!"CUSTOM".equals(provider)&&reference.isBlank())throw invalid("预置搜索服务须配置API Key凭证引用");
        if(config.containsKey("credentialPrefix")&&!(config.get("credentialPrefix") instanceof String))throw invalid("credentialPrefix必须为字符串");
        if(config.get("credentialPrefix") instanceof String prefix&&(prefix.contains("\r")||prefix.contains("\n")))throw invalid("credentialPrefix不能包含换行");
        String credentialHeader="CUSTOM".equals(provider)?option(options,"credentialHeader","Authorization"):"Authorization";
        validateCredentialHeader(credentialHeader);
        for(var header:object(config,"headers").entrySet()) {
            String key=header.getKey();String lower=key.toLowerCase(Locale.ROOT);
            if(!headerName(key)||RESERVED_HEADERS.contains(lower)||key.equalsIgnoreCase(credentialHeader))throw invalid("鉴权及身份头必须由服务器生成");
            if(!(header.getValue() instanceof String value)||value.contains("\r")||value.contains("\n"))throw invalid("联网搜索headers必须为有效的字符串请求头");
        }
        if("ALIYUN".equals(provider)) {
            String engine=option(options,"engineType","CNLiteBasic");
            if(!Set.of("CNLiteBasic","CNAuto","GlobalAdvanced").contains(engine))throw invalid("阿里云IQS引擎无效");
            if("CNAuto".equals(engine)&&max>10)throw invalid("阿里云IQS CNAuto最多返回10条结果");
        }
        Map<String,Object> schema=inputSchema(config);
        if("CUSTOM".equals(provider)) {
            String queryField=option(options,"queryField","query"),countField=option(options,"countField","count");
            if(queryField.equals(countField))throw invalid("queryField与countField不能相同");
            Map<String,Object> parameters=object(options,"parameters");
            Set<String> targets=new HashSet<>();
            Map<String,Object> properties=object(schema,"properties"),mappingRules=object(config,"parameterMapping");
            for(String key:mappingRules.keySet())if(!properties.containsKey(key))throw invalid("参数映射引用了未声明的参数："+key);
            for(String key:properties.keySet()) {
                Map<String,Object> rule=object(mappingRules,key);
                String location=option(rule,"in","GET".equals(method)?"query":"body");
                if(!location.equals("GET".equals(method)?"query":"body"))throw invalid("搜索动态参数须映射至当前HTTP方法的query或body");
                String target=targetField(config,key);
                if(!targets.add(target))throw invalid("搜索参数不能映射至同一下游字段："+target);
                if(parameters.containsKey(target))throw invalid("静态参数不能覆盖动态搜索参数："+target);
            }
            if("GET".equals(method)&&CapabilitySupport.httpUri(url(config,provider)).getRawQuery()!=null) {
                for(String pair:CapabilitySupport.httpUri(url(config,provider)).getRawQuery().split("&")) {
                    String key;
                    try{key=java.net.URLDecoder.decode(pair.split("=",2)[0],StandardCharsets.UTF_8);}catch(IllegalArgumentException e){throw invalid("搜索地址查询参数编码无效");}
                    if(targets.contains(key)||parameters.containsKey(key))throw invalid("搜索地址不能重复配置动态或静态查询参数");
                }
            }
            Map<String,Object> mapping=object(config,"outputMapping");
            for(String field:List.of("results","title","url","snippet","source","publishedAt")) {
                if(!mapping.containsKey(field)&&Set.of("source","publishedAt").contains(field))continue;
                String pointer=pointer(mapping,field);
                try{JsonPointer.compile(pointer);}catch(IllegalArgumentException e){throw invalid("联网搜索输出映射必须使用JSON Pointer");}
                if(!pointer.isEmpty()&&!pointer.startsWith("/"))throw invalid("联网搜索输出映射必须使用JSON Pointer");
            }
        } else if(!object(config,"parameterMapping").isEmpty())throw invalid("预置搜索服务使用固定下游参数协议，不支持自定义参数映射");
    }

    /** 无资源配置时保留标准搜索参数的通用定义。 */
    public static Map<String,Object> inputSchema() {
        return Map.of("type","object","properties",Map.of("query",Map.of("type","string","minLength",1,"maxLength",500,"description","公开网页搜索词"),"count",Map.of("type","integer","minimum",1,"maximum",50,"description","希望返回的搜索结果条数")),"required",List.of("query"),"additionalProperties",false);
    }

    /** 显式Schema覆盖默认定义，搜索角色和供应商上限仍由程序校验。 */
    public static Map<String,Object> inputSchema(Map<String,Object> config) {
        Map<String,Object> options=object(config,"body");int max=integer(options,"maxResults",5,1,50);
        String queryName=option(options,"queryInputField","query"),countName=option(options,"countInputField","count");
        if(queryName.equals(countName))throw invalid("搜索词与数量必须使用不同的模型参数名");
        Map<String,Object> defaults=new LinkedHashMap<>(inputSchema());
        Map<String,Object> baseProperties=object(defaults,"properties"),defaultCount=new LinkedHashMap<>(object(baseProperties,"count"));
        defaultCount.put("maximum",max);defaultCount.put("default",max);
        defaults.put("properties",Map.of(queryName,baseProperties.get("query"),countName,defaultCount));defaults.put("required",List.of(queryName));
        Map<String,Object> schema=ToolInputSchema.configured(config,defaults);
        if(!"object".equals(schema.get("type")))throw invalid("搜索输入Schema根类型必须为object");
        if(schema.containsKey("additionalProperties")&&!Boolean.FALSE.equals(schema.get("additionalProperties")))throw invalid("搜索输入Schema不能开放未声明参数");
        schema.put("additionalProperties",false);
        Map<String,Object> properties=new LinkedHashMap<>(object(schema,"properties"));
        for(var entry:properties.entrySet())if(!(entry.getValue() instanceof Map<?,?>))throw invalid("搜索参数定义必须为对象："+entry.getKey());
        Map<String,Object> query=ToolInputSchema.inheritedDefinition(schema,object(properties,queryName)),count=ToolInputSchema.inheritedDefinition(schema,object(properties,countName));
        if(!"string".equals(query.get("type"))||!"integer".equals(count.get("type")))throw invalid("搜索词须为string，结果数量须为integer");
        if(!CapabilitySupport.strings(schema,"required").contains(queryName))throw invalid("搜索词参数必须设为必填");
        for(String required:CapabilitySupport.strings(schema,"required"))if(!properties.containsKey(required))throw invalid("必填参数未在properties中定义："+required);
        query.putIfAbsent("minLength",1);query.putIfAbsent("maxLength",500);
        int queryMin=integer(query,"minLength",1,1,500),queryMax=integer(query,"maxLength",500,queryMin,500);
        query.put("minLength",queryMin);query.put("maxLength",queryMax);
        count.putIfAbsent("minimum",1);count.putIfAbsent("maximum",max);
        int countMin=integer(count,"minimum",1,1,max),countMax=integer(count,"maximum",max,countMin,max);
        count.putIfAbsent("default",countMax);integer(count,"default",countMax,countMin,countMax);
        properties.put(queryName,query);properties.put(countName,count);schema.put("properties",properties);
        if(!"CUSTOM".equals(option(options,"provider",""))&&!properties.keySet().equals(Set.of(queryName,countName)))throw invalid("预置搜索服务仅支持搜索词和结果数量参数");
        ToolInputSchema.validateDefinition(schema);return schema;
    }

    /** 复用平台HTTP客户端，真实下游错误原样按平台错误码传播。 */
    public static Map<String,Object> execute(CapabilityHttpClient http,ExecutionScope scope,Map<String,Object> config,Map<String,Object> arguments) {
        validateConfig(config);
        Map<String,Object> options=object(config,"body");String provider=option(options,"provider","");
        Map<String,Object> prepared=ToolInputSchema.arguments(inputSchema(config),arguments);
        String queryName=option(options,"queryInputField","query"),countName=option(options,"countInputField","count");
        if(!(prepared.get(queryName) instanceof String query)||query.isBlank()||query.codePointCount(0,query.length())>500)throw invalid("联网搜索词须为1至500字符的非空字符串");
        int max=integer(options,"maxResults",5,1,50),count=integer(prepared,countName,max,1,50);
        if(count>max)throw invalid("联网搜索count不得超过已配置maxResults");
        String url=url(config,provider),method=option(config,"method","CUSTOM".equals(provider)?"GET":"POST");
        Map<String,Object> body=new LinkedHashMap<>();
        if("ALIYUN".equals(provider)) {
            String engine=option(options,"engineType","CNLiteBasic");body.put("query",query);body.put("engineType",engine);
            body.put("contents","GlobalAdvanced".equals(engine)?Map.of("mainText",false,"markdownText",false):Map.of("mainText",false,"markdownText",false,"richMainBody",false,"summary",false));
            if(!"GlobalAdvanced".equals(engine))body.put("advancedParams",Map.of("numResults",String.valueOf(count)));
        } else if("TAVILY".equals(provider)) {
            body.put("query",query);body.put("max_results",count);body.put("include_answer",false);body.put("include_raw_content",false);
        } else {
            body.putAll(object(options,"parameters"));
            for(var entry:prepared.entrySet())body.put(targetField(config,entry.getKey()),entry.getValue());
            if("GET".equals(method))for(var entry:body.entrySet())url+=(url.contains("?")?"&":"?")+encode(entry.getKey())+"="+encode(entry.getValue());
        }
        String header="CUSTOM".equals(provider)?option(options,"credentialHeader","Authorization"):"Authorization";
        String prefix="CUSTOM".equals(provider)&&config.containsKey("credentialPrefix")?(String)config.get("credentialPrefix"):"Bearer ";
        var request=http.request(scope,url,config,header,prefix);
        if("POST".equals(method))request.setHeader("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body),StandardCharsets.UTF_8));else request.GET();
        JsonNode root;
        try{root=CapabilitySupport.JSON.readTree(http.safeText(config,new String(http.send(request.build()).body(),StandardCharsets.UTF_8)));}
        catch(ApiException e){throw e;}catch(Exception e){throw responseInvalid();}
        if(root==null||root.isNull())throw responseInvalid();
        if(!"CUSTOM".equals(provider)&&(!root.isObject()||root.hasNonNull("code")||root.hasNonNull("Code")||root.hasNonNull("error")))throw responseInvalid();
        Map<String,Object> mapping="ALIYUN".equals(provider)?Map.of("results","/pageItems","title","/title","url","/link","snippet","/snippet","source","/hostname","publishedAt","/publishedTime")
                :"TAVILY".equals(provider)?Map.of("results","/results","title","/title","url","/url","snippet","/content","publishedAt","/published_date"):object(config,"outputMapping");
        JsonNode items=root.at(pointer(mapping,"results"));if(!items.isArray())throw responseInvalid();
        List<Map<String,Object>> results=new ArrayList<>();
        for(JsonNode item:items) {
            if(!item.isObject())throw responseInvalid();
            Map<String,Object> result=new LinkedHashMap<>();
            for(String field:List.of("title","url","snippet","source","publishedAt")) {
                if(Set.of("source","publishedAt").contains(field)&&!mapping.containsKey(field))continue;
                JsonNode value=item.at(pointer(mapping,field));
                if(Set.of("source","publishedAt").contains(field)&&(value.isMissingNode()||value.isNull()))continue;
                if(!value.isTextual())throw responseInvalid();String text=value.textValue();
                if("url".equals(field))try{CapabilitySupport.httpUri(text);}catch(ApiException e){throw responseInvalid();}
                result.put(field,text);
            }
            // 校验所有条目再裁剪，不能把畸形响应误报为有效搜索结果。
            if(results.size()<count)results.add(result);
        }
        return Map.of("status",results.isEmpty()?"NO_DATA":"SUCCESS","query",query,"results",results);
    }

    private static String targetField(Map<String,Object> config,String parameter) {
        Map<String,Object> options=object(config,"body"),rule=object(object(config,"parameterMapping"),parameter);
        String fallback=parameter.equals(option(options,"queryInputField","query"))?option(options,"queryField","query")
                :parameter.equals(option(options,"countInputField","count"))?option(options,"countField","count"):parameter;
        return option(rule,"name",fallback);
    }

    private static String url(Map<String,Object> config,String provider){return option(config,"url","ALIYUN".equals(provider)?ALIYUN_URL:"TAVILY".equals(provider)?TAVILY_URL:"");}
    private static String option(Map<String,Object> map,String key,String fallback){Object value=map.get(key);if(value==null)return fallback;if(!(value instanceof String text))throw invalid(key+"必须为字符串");return text.isBlank()?fallback:text;}
    private static int integer(Map<String,Object> map,String key,int fallback,int min,int max){if(!map.containsKey(key))return fallback;Object value=map.get(key);if(!(value instanceof Number number)||!Double.isFinite(number.doubleValue())||number.doubleValue()!=number.intValue()||number.intValue()<min||number.intValue()>max)throw invalid(key+"须为"+min+"至"+max+"之间的整数");return number.intValue();}
    private static Map<String,Object> object(Map<String,Object> map,String key){Object value=map.get(key);if(value==null)return Map.of();if(!(value instanceof Map<?,?>))throw invalid(key+"必须为对象");return CapabilitySupport.object(map,key);}
    private static String pointer(Map<String,Object> map,String field){if(!map.containsKey(field))return "/"+field;if(!(map.get(field) instanceof String text))throw invalid("联网搜索输出映射必须使用JSON Pointer");return text;}
    private static boolean headerName(String header){return header.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+");}
    private static void validateCredentialHeader(String header){if(!headerName(header)||(!"authorization".equalsIgnoreCase(header)&&RESERVED_HEADERS.contains(header.toLowerCase(Locale.ROOT)))||"content-type".equalsIgnoreCase(header))throw invalid("联网搜索凭证头无效");}
    private static String encode(Object value){return URLEncoder.encode(value instanceof String text?text:CapabilitySupport.json(value),StandardCharsets.UTF_8).replace("+","%20");}
    private static ApiException invalid(String message){return CapabilitySupport.error(422,"VALIDATION_FAILED",message);}
    private static ApiException responseInvalid(){return CapabilitySupport.error(502,"DOWNSTREAM_RESPONSE_INVALID","搜索服务返回无效结果");}
}
