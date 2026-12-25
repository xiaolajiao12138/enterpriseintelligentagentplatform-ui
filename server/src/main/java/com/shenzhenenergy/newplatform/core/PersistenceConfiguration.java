package com.shenzhenenergy.newplatform.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import javax.sql.DataSource;

/** 为领域关系模型加载 MyBatis XML；Jackson 2 用于框架状态，HTTP 栈可独立使用 Jackson 3。 */
@Configuration
@MapperScan(basePackages="com.shenzhenenergy.newplatform.persistence",annotationClass=org.apache.ibatis.annotations.Mapper.class)
public class PersistenceConfiguration {
    /** 为框架与持久化提供 Jackson 2，不覆盖 Boot 的 Jackson 3 类型。 */
    @Bean public ObjectMapper platformObjectMapper() {return JsonMapper.builder().findAndAddModules().build();}
    /** 加载本平台 Mapper，禁止使用旧平台 SQL。 */
    @Bean public SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
        SqlSessionFactoryBean bean=new SqlSessionFactoryBean();bean.setDataSource(dataSource);
        // 离线迁移单独装配源表Mapper，运行服务不加载任何旧万能表查询。
        var mappings=new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/**/*.xml");
        bean.setMapperLocations(java.util.Arrays.stream(mappings).filter(resource->!resource.toString().contains("/mapper/migration/")).toArray(org.springframework.core.io.Resource[]::new));
        org.apache.ibatis.session.Configuration config=new org.apache.ibatis.session.Configuration();config.setMapUnderscoreToCamelCase(true);bean.setConfiguration(config);return bean.getObject();
    }
    /** 组合保存使用显式短事务，避免同类方法调用绕过代理事务。 */
    @Bean public TransactionTemplate platformTransactionTemplate(PlatformTransactionManager manager) {return new TransactionTemplate(manager);}
}
