package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import io.agentscope.core.util.JsonUtils;
import java.util.*;
import java.util.regex.*;

/** 只从用户输入和配置默认变量装配提示词，不解释代码、表达式或资源依赖。 */
public final class PromptTemplate {
    private static final Pattern VARIABLE=Pattern.compile("\\{\\{\\s*(input(?:\\.[A-Za-z_][A-Za-z0-9_.]*)?|[A-Za-z_][A-Za-z0-9_.]*)\\s*}}");
    private PromptTemplate(){}

    /** 解析原始输入并校验显式 Schema；没有 Schema 的旧资源继续接受自由文本。 */
    public static Object input(String raw,Map<String,Object> config){
        Map<String,Object> schema=AgentExecution.object(config.get("inputSchema"));Object value;
        try{value=JsonUtils.getJsonCodec().fromJson(raw,Object.class);}
        catch(RuntimeException ignored){
            Object type=schema.get("type");
            if(!schema.isEmpty()&&!"string".equals(type)&&!(type instanceof List<?> types&&types.contains("string")))
                throw new ApiException(422,"VALIDATION_FAILED","input必须是有效JSON；字符串Schema可直接填写文本");
            value=raw;
        }
        RuntimeSchema.validate(value,schema,"input");return value;
    }

    /** 输入字段覆盖同名默认变量，input 保留原始结构；缺失变量置空且不二次展开替换内容。 */
    public static String render(String template,Object input,Map<String,Object> defaults){
        Map<String,Object> variables=new LinkedHashMap<>(defaults);
        if(input instanceof Map<?,?> fields)fields.forEach((key,value)->variables.put(String.valueOf(key),value));
        variables.put("input",input);Matcher matcher=VARIABLE.matcher(template);StringBuffer result=new StringBuffer();
        while(matcher.find())matcher.appendReplacement(result,Matcher.quoteReplacement(text(path(variables,matcher.group(1)))));
        matcher.appendTail(result);return result.toString();
    }

    /** 返回提供商支持的原生推理档位；未配置保持提供商默认，不静默忽略无效选项。 */
    public static String reasoningEffort(Map<String,Object> config,Map<String,Object> model){
        String effort=UsageService.text(config,"reasoningEffort").trim();if(effort.isEmpty())return null;
        if(!Set.of("low","medium","high").contains(effort))throw new ApiException(400,"VALIDATION_FAILED","reasoningEffort仅支持low、medium、high");
        if(!UsageService.strings(model.get("supportedReasoningEfforts")).contains(effort))
            throw new ApiException(422,"CAPABILITY_NOT_SUPPORTED","该模型未声明支持所选reasoningEffort");
        return effort;
    }

    private static Object path(Object value,String name){for(String key:name.split("\\.")){if(!(value instanceof Map<?,?> map)||!map.containsKey(key))return null;value=map.get(key);}return value;}
    private static String text(Object value){return value==null?"":value instanceof String s?s:JsonUtils.getJsonCodec().toJson(value);}
}
