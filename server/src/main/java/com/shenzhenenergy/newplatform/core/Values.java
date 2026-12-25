package com.shenzhenenergy.newplatform.core;

import java.util.*;

/** 配置 JSON 的基础读取，业务字段仍由所属领域显式校验。 */
public final class Values {
    private Values() {}
    /** 读取字符串，缺省为空。 */
    public static String text(Map<String,?> map,String key) { return text(map,key,""); }
    /** 读取字符串并保留调用方指定默认值。 */
    public static String text(Map<String,?> map,String key,String fallback) { Object v=map.get(key); return v==null?fallback:String.valueOf(v); }
    /** 读取整型设置，拒绝不合法值。 */
    public static long number(Map<String,?> map,String key,long fallback) { Object v=map.get(key); if(v==null)return fallback; try{return v instanceof Number n?n.longValue():Long.parseLong(String.valueOf(v));}catch(Exception e){throw new ApiException(400,"VALIDATION_FAILED",key+" 必须为整数");} }
    /** 读取布尔设置。 */
    public static boolean bool(Map<String,?> map,String key,boolean fallback) {Object v=map.get(key); return v==null?fallback:v instanceof Boolean b?b:Boolean.parseBoolean(String.valueOf(v));}
    /** 读取嵌套对象并复制，避免修改共享配置。 */
    public static Map<String,Object> object(Map<String,?> map,String key) {Object v=map.get(key);if(v==null)return new LinkedHashMap<>();if(!(v instanceof Map<?,?> source))throw new ApiException(400,"VALIDATION_FAILED",key+" 必须为对象");Map<String,Object> result=new LinkedHashMap<>();source.forEach((k,val)->result.put(String.valueOf(k),val));return result;}
    /** 读取字符串列表，其他类型明确失败。 */
    public static List<String> strings(Map<String,?> map,String key) {Object v=map.get(key);if(v==null)return List.of();if(!(v instanceof List<?> list))throw new ApiException(400,"VALIDATION_FAILED",key+" 必须为数组");return list.stream().map(String::valueOf).toList();}
    /** 平台负责生成资源与运行标识。 */
    public static String id() {return UUID.randomUUID().toString();}
}
