package com.chinazhouwy.reference;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.Map;

/** 与飞书入口平级。只扫描当前包，不启动长连接，不加载其他应用的工作区。 */
@Configuration(proxyBeanMethods = false)
@ComponentScan
@EnableAutoConfiguration
@EnableTransactionManagement
@EnableScheduling
public class ReferenceServer {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(ReferenceServer.class);
        app.setDefaultProperties(Map.of("server.address", "127.0.0.1", "server.port", "18874",
                "spring.config.name", "assistant", "spring.web.resources.add-mappings", "false",
                "spring.task.scheduling.pool.size", "3", "server.shutdown", "graceful"));
        app.run(args);
    }

    @Bean(destroyMethod = "close")
    HikariDataSource dataSource() {
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl("jdbc:h2:file:./data/assistant;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE");
        pool.setMaximumPoolSize(8);
        new ResourceDatabasePopulator(new ClassPathResource("reference/schema.sql")).execute(pool);
        return pool;
    }

    @Bean JdbcTemplate jdbc(DataSource db) { return new JdbcTemplate(db); }

    @Bean DataSourceTransactionManager transactionManager(DataSource db) {
        return new DataSourceTransactionManager(db);
    }

    @Bean WorkspaceMapper mapper(DataSource db) throws Exception {
        SqlSessionFactoryBean builder = new SqlSessionFactoryBean();
        builder.setDataSource(db);
        var factory = builder.getObject();
        factory.getConfiguration().addMapper(WorkspaceMapper.class);
        return new SqlSessionTemplate(factory).getMapper(WorkspaceMapper.class);
    }

    @Bean ModelConfig settings() throws IOException { return ModelConfig.loadProperties(); }

    @Bean OpenAIChatModel model(ModelConfig config) {
        return OpenAIChatModel.builder().apiKey(config.apiKey()).baseUrl(config.baseUrl())
                .modelName(config.model()).nativeStructuredOutput(false).stream(true).build();
    }
}
