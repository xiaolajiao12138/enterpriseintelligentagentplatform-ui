package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import java.util.Map;

/** 编译期注册的Java只读查询SPI；配置只选择handlerId，不接受类名、反射入口或代码。 */
public interface JavaQueryTool {
    /** 返回稳定注册名，供维护者选择固定查询实现。 */
    String handlerId();
    /** 返回维护者可读的查询名称。 */
    String name();
    /** 说明该查询读取的真实业务内容。 */
    String description();
    /** 返回唯一可信参数Schema，由平台同时用于模型描述与执行校验。 */
    Map<String,Object> inputSchema();
    /** 在已授权运行范围内读取数据，arguments只包含通过Schema校验的业务参数。 */
    Map<String,Object> query(ExecutionScope scope,Map<String,Object> arguments);
}
