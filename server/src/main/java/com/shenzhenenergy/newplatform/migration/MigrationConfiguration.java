package com.shenzhenenergy.newplatform.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import javax.sql.DataSource;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** 离线最小Spring上下文；由CLI显式注册，不标@Component/Configuration，避免被线上根包扫描加载。 */
@ComponentScan(basePackages = "com.shenzhenenergy.newplatform.persistence", useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {LegacyImportHandler.class, PersistenceSupport.class}))
@MapperScan(basePackages = {"com.shenzhenenergy.newplatform.persistence", "com.shenzhenenergy.newplatform.migration"},
        annotationClass = org.apache.ibatis.annotations.Mapper.class)
public class MigrationConfiguration {
    /** 使用应用同名数据库环境参数，强制目标schema且不启动Boot自动配置。 */
    @Bean public DataSource migrationDataSource(MigrationOptions options) {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("org.postgresql.Driver");
        source.setUrl(options.jdbcUrl()); source.setUsername(options.username()); source.setPassword(options.password());
        source.setConnectionProperties(options.connectionProperties());
        return source;
    }

    /** 只供离线JSON转换，不注册HTTP或模型客户端。 */
    @Bean public ObjectMapper migrationJson() { return JsonMapper.builder().findAndAddModules().build(); }

    /** 加载领域XML并关闭SQL/参数日志，避免源正文或凭证进入控制台。 */
    @Bean public SqlSessionFactory migrationSqlSessionFactory(DataSource source) throws Exception {
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean(); factory.setDataSource(source);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/**/*.xml"));
        org.apache.ibatis.session.Configuration configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true); configuration.setCacheEnabled(false);
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT); configuration.setLogImpl(NoLoggingImpl.class);
        factory.setConfiguration(configuration); return factory.getObject();
    }

    /** 所有导入器共享同一DataSource事务，账本不会先于业务数据提交。 */
    @Bean public DataSourceTransactionManager migrationTransactionManager(DataSource source) { return new DataSourceTransactionManager(source); }

    /** 领域内部锁事务加入离线kind事务，避免半类别提交。 */
    @Bean public TransactionTemplate migrationTransactionTemplate(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
}
