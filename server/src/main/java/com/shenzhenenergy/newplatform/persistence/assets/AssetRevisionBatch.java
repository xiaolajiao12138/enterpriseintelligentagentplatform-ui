package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.*;
import java.util.function.Function;
import org.apache.ibatis.exceptions.TooManyResultsException;

/** 单次目录请求的类型行与关系行；只缓存本次选中版本，不改变单资源和墓碑读取。 */
final class AssetRevisionBatch {
    Map<String,AssetRows.AgentDefinition> agents=Map.of();
    Map<String,AssetRows.ModelDefinition> models=Map.of();
    Map<String,AssetRows.ToolDefinition> tools=Map.of();
    Map<String,AssetRows.HttpRequestDefinition> httpRequests=Map.of();
    Map<String,AssetRows.ScriptDefinition> scripts=Map.of();
    Map<String,AssetRows.SkillDefinition> skills=Map.of();
    Map<String,AssetRows.McpDefinition> mcps=Map.of();
    Map<String,AssetRows.WorkflowDefinition> workflows=Map.of();
    Map<String,AssetRows.KnowledgeBaseDefinition> knowledgeBases=Map.of();
    Map<String,AssetRows.GraphDefinition> graphs=Map.of();
    Map<String,List<AssetRows.RevisionTag>> tags=Map.of();
    Map<String,List<AssetRows.Dependency>> dependencies=Map.of();
    Map<String,List<AssetRows.ModelCapability>> capabilities=Map.of();
    Map<String,List<AssetRows.McpTool>> mcpTools=Map.of();
    Map<String,List<AssetRows.McpAllowedTool>> allowedTools=Map.of();
    Map<String,List<AssetRows.WorkflowNode>> nodes=Map.of();
    Map<String,List<AssetRows.WorkflowEdge>> edges=Map.of();

    /** 保留单行Mapper的唯一性语义，重复草稿或发布号仍显式报错。 */
    static <T> Map<String,T> index(List<T> rows,Function<T,String> key){
        var result=new LinkedHashMap<String,T>();
        for(T row:rows)if(result.putIfAbsent(key.apply(row),row)!=null)throw new TooManyResultsException("资源批量读取发现重复唯一行");
        return result;
    }

    /** 关系SQL已按ordinal排序，分组时保持各父版本内的原始顺序。 */
    static <T> Map<String,List<T>> group(List<T> rows,Function<T,String> key){
        var result=new LinkedHashMap<String,List<T>>();
        for(T row:rows)result.computeIfAbsent(key.apply(row),ignored->new ArrayList<>()).add(row);
        return result;
    }
}
