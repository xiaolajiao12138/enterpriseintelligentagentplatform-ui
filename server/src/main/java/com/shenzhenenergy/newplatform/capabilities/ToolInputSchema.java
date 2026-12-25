package com.shenzhenenergy.newplatform.capabilities;

import com.networknt.schema.*;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.resource.ClasspathResourceLoader;
import com.networknt.schema.resource.InputStreamSource;
import com.networknt.schema.resource.SchemaLoader;
import com.networknt.schema.path.NodePath;
import com.networknt.schema.path.PathType;
import com.shenzhenenergy.newplatform.core.ApiException;
import java.util.*;

/** 工具参数定义、默认值和固定实现的说明覆盖共用同一入口。 */
public final class ToolInputSchema {
    private static final Set<String> DOCUMENTATION=Set.of("description","title","examples");
    private static final Set<String> SCHEMA_MAPS=Set.of("properties","patternProperties","$defs","dependentSchemas","definitions");
    private static final Set<String> SCHEMA_CHILDREN=Set.of("items","contains","not","if","then","else","additionalProperties","unevaluatedProperties","propertyNames","contentSchema");
    private static final Set<String> SCHEMA_LISTS=Set.of("allOf","anyOf","oneOf","prefixItems");
    private ToolInputSchema() {}

    /** 只有省略、null或空对象回退；显式配置必须是合法对象Schema。 */
    public static Map<String,Object> configured(Map<String,Object> config,Map<String,Object> fallback) {
        Object value=config.get("inputSchema");
        if(value==null)return copy(fallback);
        if(!(value instanceof Map<?,?>))throw invalid("输入参数Schema必须为对象");
        Map<String,Object> schema=CapabilitySupport.object(config,"inputSchema");
        if(schema.isEmpty())return copy(fallback);
        validateDefinition(schema);return copy(schema);
    }

    /** 发布和运行均关闭远程引用，避免配置Schema触发外部访问。 */
    public static void validateDefinition(Map<String,Object> schema) {
        if(schema.isEmpty())return;
        if(schema.containsKey("type")&&!"object".equals(schema.get("type")))throw invalid("工具输入Schema根类型必须为object");
        try {
            var registry=registry();
            if(!registry.getSchema(SchemaLocation.of("https://json-schema.org/draft/2020-12/schema")).validate(CapabilitySupport.JSON.valueToTree(schema)).isEmpty())throw invalid("输入参数Schema不符合Draft 2020-12规范");
            Schema compiled=compile(schema);compiled.initializeValidators();
            validateDefaults(compiled,schema,new NodePath(PathType.JSON_POINTER));
        }catch(ApiException error){throw error;}catch(RuntimeException error){throw invalid("输入参数Schema配置无效");}
    }

    /** 默认只补省略的字段；显式null、false、0及空串均保留后校验。 */
    public static Map<String,Object> arguments(Map<String,Object> schema,Map<String,Object> arguments) {
        if(arguments==null)throw invalid("工具参数必须为对象");
        Map<String,Object> result=applyDefaults(schema,schema,arguments,0);
        if(schema.isEmpty())return result;
        try {
            var errors=compile(schema).validate(CapabilitySupport.JSON.valueToTree(result));
            if(!errors.isEmpty())throw invalid(errors.stream().map(error->error.getMessage()).limit(6).reduce((a,b)->a+"; "+b).orElse("参数不符合Schema"));
        }catch(ApiException error){throw error;}catch(RuntimeException error){throw invalid("输入参数Schema配置无效");}
        return result;
    }

    /** Java和绑定脚本只接受说明覆盖，不能用页面参数改写固定实现的契约。 */
    public static Map<String,Object> documented(Map<String,Object> baseline,Map<String,Object> config) {
        Map<String,Object> configured=configured(config,baseline);
        return mergeDocumentation(baseline,configured);
    }

    private static Map<String,Object> mergeDocumentation(Map<String,Object> baseline,Map<String,Object> configured) {
        Map<String,Object> result=copy(baseline);
        for(var entry:configured.entrySet()) {
            String key=entry.getKey();Object value=entry.getValue();
            if(DOCUMENTATION.contains(key)){result.put(key,value);continue;}
            if(SCHEMA_MAPS.contains(key)&&value instanceof Map<?,?> properties) {
                Map<String,Object> original=CapabilitySupport.object(baseline,key),merged=copy(original);
                for(var property:properties.entrySet()) {
                    String name=String.valueOf(property.getKey());Object expected=original.get(name);
                    if(!(expected instanceof Map<?,?>)||!(property.getValue() instanceof Map<?,?>)) {
                        if(!Objects.equals(expected,property.getValue()))throw invalid("固定能力只允许修改参数说明："+name);
                    } else merged.put(name,mergeDocumentation(CapabilitySupport.object(original,name),CapabilitySupport.object(CapabilitySupport.object(configured,key),name)));
                }
                result.put(key,merged);
            } else if(SCHEMA_CHILDREN.contains(key)&&value instanceof Map<?,?>&&baseline.get(key) instanceof Map<?,?>)result.put(key,mergeDocumentation(CapabilitySupport.object(baseline,key),asObject(value)));
            else if(SCHEMA_LISTS.contains(key)&&value instanceof List<?> schemas&&baseline.get(key) instanceof List<?> originals&&schemas.size()==originals.size()) {
                var merged=new ArrayList<Object>();
                for(int i=0;i<schemas.size();i++) {
                    Object original=originals.get(i),updated=schemas.get(i);
                    if(original instanceof Map<?,?>&&updated instanceof Map<?,?>)merged.add(mergeDocumentation(asObject(original),asObject(updated)));
                    else if(Objects.equals(original,updated))merged.add(original);
                    else throw invalid("固定能力只允许修改参数说明："+key);
                }
                result.put(key,merged);
            } else if(!Objects.equals(baseline.get(key),value))throw invalid("固定能力只允许修改参数说明："+key);
        }
        return result;
    }

    private static Map<String,Object> applyDefaults(Map<String,Object> root,Map<String,Object> schema,Map<String,Object> arguments,int depth) {
        if(depth>64)throw invalid("参数默认值嵌套过深，请检查递归定义");
        Map<String,Object> result=copy(arguments);
        for(Map<String,Object> part:defaultParts(root,schema,new HashSet<>())) {
            CapabilitySupport.object(part,"properties").forEach((name,value)->{
                if(!(value instanceof Map<?,?>))return;
                Map<String,Object> property=asObject(value);
                if(!result.containsKey(name))for(Map<String,Object> definition:defaultParts(root,property,new HashSet<>()))if(definition.containsKey("default")){result.put(name,definition.get("default"));break;}
                if(result.containsKey(name))result.put(name,defaultValue(root,property,result.get(name),depth+1));
            });
        }
        return result;
    }

    private static Object defaultValue(Map<String,Object> root,Map<String,Object> schema,Object value,int depth) {
        if(value instanceof Map<?,?>)return applyDefaults(root,schema,asObject(value),depth);
        if(value instanceof List<?> items) {
            List<?> result=items;
            for(var part:defaultParts(root,schema,new HashSet<>()))if(part.get("items") instanceof Map<?,?>) {
                Map<String,Object> itemSchema=CapabilitySupport.object(part,"items");
                result=result.stream().map(item->defaultValue(root,itemSchema,item,depth+1)).toList();
            }
            return result;
        }
        return value;
    }

    static Map<String,Object> inheritedDefinition(Map<String,Object> root,Map<String,Object> schema) {
        var definition=new LinkedHashMap<String,Object>();
        for(var part:defaultParts(root,schema,new HashSet<>()))part.forEach(definition::putIfAbsent);
        return definition;
    }

    /** 只对明确共同生效的Schema补默认值，不猜测anyOf/oneOf的分支。 */
    private static List<Map<String,Object>> defaultParts(Map<String,Object> root,Map<String,Object> schema,Set<String> references) {
        var parts=new ArrayList<Map<String,Object>>();parts.add(schema);
        if(schema.get("$ref") instanceof String ref&&references.add(ref)) {
            String fragment=java.net.URI.create(ref).getFragment();
            if(fragment!=null&&(fragment.isEmpty()||fragment.startsWith("/"))) {
                var node=CapabilitySupport.JSON.valueToTree(root).at(fragment);
                if(node.isObject())parts.addAll(defaultParts(root,CapabilitySupport.JSON.convertValue(node,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),references));
            } else if(fragment!=null){Map<String,Object> target=anchor(root,fragment);if(target!=null)parts.addAll(defaultParts(root,target,references));}
        }
        if(schema.get("allOf") instanceof List<?> schemas)for(Object item:schemas)if(item instanceof Map<?,?>)parts.addAll(defaultParts(root,asObject(item),new HashSet<>(references)));
        return parts;
    }

    private static Map<String,Object> anchor(Map<String,Object> schema,String name) {
        if(name.equals(schema.get("$anchor")))return schema;
        for(var entry:schema.entrySet()) {
            Object value=entry.getValue();Collection<?> children=SCHEMA_MAPS.contains(entry.getKey())&&value instanceof Map<?,?> map?map.values()
                    :SCHEMA_LISTS.contains(entry.getKey())&&value instanceof List<?> list?list:SCHEMA_CHILDREN.contains(entry.getKey())?Collections.singletonList(value):List.of();
            for(Object child:children)if(child instanceof Map<?,?>){var found=anchor(asObject(child),name);if(found!=null)return found;}
        }
        return null;
    }

    @SuppressWarnings("unchecked") private static Map<String,Object> asObject(Object value){return (Map<String,Object>)value;}
    private static Map<String,Object> copy(Map<String,Object> source){return new LinkedHashMap<>(source);}
    private static Schema compile(Map<String,Object> schema){checkReferences(schema);return registry().getSchema(CapabilitySupport.JSON.valueToTree(schema));}
    private static SchemaRegistry registry() {
        var classpath=new ClasspathResourceLoader(()->ToolInputSchema.class.getClassLoader());
        var loader=new SchemaLoader(SchemaLoader.builder().fetchRemoteResources(false).build()){
            @Override protected InputStreamSource getClasspathResource(AbsoluteIri iri){return classpath.getResource(iri);}
        };
        return SchemaRegistry.withDefaultDialect(Dialects.getDraft202012(),builder->builder.schemaLoader(loader));
    }
    private static void validateDefaults(Schema compiled,Map<String,Object> schema,NodePath path) {
        if(schema.containsKey("default")&&!compiled.getSubSchema(path).validate(CapabilitySupport.JSON.valueToTree(schema.get("default"))).isEmpty())throw invalid("参数默认值不符合Schema："+path);
        for(var entry:schema.entrySet()) {
            String key=entry.getKey();Object value=entry.getValue();
            if(Set.of("properties","patternProperties","$defs","dependentSchemas","definitions").contains(key)&&value instanceof Map<?,?> schemas) {
                for(var child:schemas.entrySet())if(child.getValue() instanceof Map<?,?>)validateDefaults(compiled,asObject(child.getValue()),path.append(key).append(String.valueOf(child.getKey())));
            } else if(Set.of("allOf","anyOf","oneOf","prefixItems").contains(key)&&value instanceof List<?> schemas) {
                for(int i=0;i<schemas.size();i++)if(schemas.get(i) instanceof Map<?,?>)validateDefaults(compiled,asObject(schemas.get(i)),path.append(key).append(i));
            } else if(Set.of("items","contains","not","if","then","else","additionalProperties","unevaluatedProperties","propertyNames","contentSchema").contains(key)&&value instanceof Map<?,?>)validateDefaults(compiled,asObject(value),path.append(key));
        }
    }
    private static void checkReferences(Object value) {
        if(!(value instanceof Map<?,?> map))return;
        for(var entry:map.entrySet()) {
            String key=String.valueOf(entry.getKey());
            if(Set.of("$ref","$dynamicRef","$recursiveRef").contains(key)&&(!(entry.getValue() instanceof String ref)||!ref.startsWith("#")))throw invalid("输入参数Schema仅支持文档内引用");
            if("$schema".equals(key)&&!Set.of("https://json-schema.org/draft/2020-12/schema","https://json-schema.org/draft/2020-12/schema#").contains(String.valueOf(entry.getValue())))throw invalid("输入参数Schema仅支持Draft 2020-12");
            if(Set.of("properties","patternProperties","$defs","dependentSchemas","definitions").contains(key)&&entry.getValue() instanceof Map<?,?> schemas)schemas.values().forEach(ToolInputSchema::checkReferences);
            else if(Set.of("allOf","anyOf","oneOf","prefixItems").contains(key)&&entry.getValue() instanceof List<?> schemas)schemas.forEach(ToolInputSchema::checkReferences);
            else if(Set.of("items","contains","not","if","then","else","additionalProperties","unevaluatedProperties","propertyNames","contentSchema").contains(key))checkReferences(entry.getValue());
        }
    }
    private static ApiException invalid(String message){return CapabilitySupport.error(422,"VALIDATION_FAILED",message);}
}
