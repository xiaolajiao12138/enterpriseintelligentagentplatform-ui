package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.util.*;

/** 执行输入和结构化模型结果的基础 JSON Schema 校验，不解释脚本或任意表达式。 */
public final class RuntimeSchema {
    private RuntimeSchema(){}

    /** 验证受支持的结构、必填、枚举与数值/长度边界，错误定位到具体字段。 */
    public static void validate(Object value,Map<String,Object> schema,String path){
        if(schema.isEmpty())return;
        Object declared=schema.get("type");List<String> types=declared instanceof String s?List.of(s):UsageService.strings(declared);
        if(!types.isEmpty()&&types.stream().noneMatch(type->matches(value,type)))fail(path,"类型不符合"+types);
        if(schema.get("enum") instanceof List<?> allowed&&!allowed.contains(value))fail(path,"不在允许取值中");
        if(value instanceof Map<?,?> object){
            for(String required:UsageService.strings(schema.get("required")))if(!object.containsKey(required))fail(path+"."+required,"缺少必填字段");
            Map<String,Object> properties=AgentExecution.object(schema.get("properties"));
            object.forEach((key,item)->{if(properties.containsKey(key.toString()))validate(item,AgentExecution.object(properties.get(key.toString())),path+"."+key);else if(Boolean.FALSE.equals(schema.get("additionalProperties")))fail(path+"."+key,"未声明字段");});
        }
        if(value instanceof List<?> list){
            bound(list.size(),schema,"minItems","maxItems",path);
            Map<String,Object> items=AgentExecution.object(schema.get("items"));for(int i=0;i<list.size();i++)validate(list.get(i),items,path+"["+i+"]");
        }
        if(value instanceof String text)bound(text.codePointCount(0,text.length()),schema,"minLength","maxLength",path);
        if(value instanceof Number number)bound(number.doubleValue(),schema,"minimum","maximum",path);
    }

    private static boolean matches(Object v,String type){return switch(type){case "null"->v==null;case "object"->v instanceof Map<?,?>;case "array"->v instanceof List<?>;case "string"->v instanceof String;case "boolean"->v instanceof Boolean;case "number"->v instanceof Number;case "integer"->v instanceof Number n&&n.doubleValue()==Math.rint(n.doubleValue());default->throw new ApiException(400,"VALIDATION_FAILED","不支持的schema类型："+type);};}
    private static void bound(double v,Map<String,Object>s,String minimum,String maximum,String path){if(s.get(minimum) instanceof Number min&&v<min.doubleValue())fail(path,"小于"+minimum);if(s.get(maximum) instanceof Number max&&v>max.doubleValue())fail(path,"超过"+maximum);}
    private static void fail(String path,String reason){throw new ApiException(422,"VALIDATION_FAILED",path+"："+reason);}
}
