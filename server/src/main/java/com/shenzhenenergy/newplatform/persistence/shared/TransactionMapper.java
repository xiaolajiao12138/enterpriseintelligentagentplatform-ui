package com.shenzhenenergy.newplatform.persistence.shared;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 仅提供PostgreSQL事务锁和schema核验，不承载任何领域数据。 */
@Mapper
public interface TransactionMapper {
    /** 等待固定业务键的事务级锁，事务结束自动释放。 */
    void lock(@Param("lockKey")long lockKey);
    /** 返回连接当前模式，防止迁移或运行误写旧业务模式。 */
    String currentSchema();
}
