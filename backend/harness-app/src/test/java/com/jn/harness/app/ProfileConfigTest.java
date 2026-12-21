package com.jn.harness.app;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProfileConfigTest {

    @Test
    void prodConfigCanBeParsedAndResolved() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application-prod", new ClassPathResource("application-prod.yml"));
        assertThat(sources).isNotEmpty();

        StandardEnvironment env = new StandardEnvironment();
        sources.forEach(env.getPropertySources()::addFirst);

        assertThat(env.getProperty("harness.env")).isEqualTo("prod");
        assertThat(env.getProperty("spring.datasource.driver-class-name")).isEqualTo("com.mysql.cj.jdbc.Driver");
        assertThat(env.resolvePlaceholders("${spring.datasource.url}")).contains("jdbc:mysql://localhost:3306/harness");
        assertThat(env.getProperty("harness.vector-store.type")).isEqualTo("milvus");
        assertThat(env.getProperty("harness.graph-store.type")).isEqualTo("neo4j");
        assertThat(env.getProperty("harness.metrics-store.type")).isEqualTo("clickhouse");
        assertThat(env.getProperty("harness.object-store.type")).isEqualTo("minio");
        assertThat(env.getProperty("harness.registry.type")).isEqualTo("nacos");
        assertThat(env.getProperty("harness.sandbox.mode")).isEqualTo("docker");
        assertThat(env.getProperty("harness.llm.mode")).isEqualTo("openai-compatible");
        assertThat(env.getProperty("spring.data.redis.host")).isNotBlank();
        assertThat(env.getProperty("spring.rabbitmq.host")).isNotBlank();
    }

    @Test
    void localConfigUsesH2AndLocalFallbacks() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application-local", new ClassPathResource("application-local.yml"));
        StandardEnvironment env = new StandardEnvironment();
        sources.forEach(env.getPropertySources()::addFirst);

        assertThat(env.getProperty("harness.env")).isEqualTo("local");
        assertThat(env.getProperty("spring.datasource.url")).contains("jdbc:h2:mem:harness");
        assertThat(env.getProperty("spring.sql.init.schema-locations")).isEqualTo("classpath:db/migration/V1__init.sql");
        assertThat(env.getProperty("harness.sandbox.mode")).isEqualTo("local");
        assertThat(env.getProperty("harness.llm.mode")).isEqualTo("stub");
    }
}
