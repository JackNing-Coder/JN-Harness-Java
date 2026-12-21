package com.jn.harness.app.console.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.web.ConsoleServiceTokenFilter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * 控制台 Web 装配：注册服务令牌过滤器（位于 TraceFilter 之后）并配置可选的跨域规则。
 */
@Configuration
@EnableConfigurationProperties(ConsoleProperties.class)
public class ConsoleWebConfiguration implements WebMvcConfigurer {

    private static final String[] CORS_ALLOWED_HEADERS = {
            "X-Tenant-Id", "X-User-Id", "X-Role", "X-Trace-Id", "X-Service-Token",
            "X-Agent-Id", "X-Execution-Id", "Last-Event-ID", "Content-Type", "Accept"
    };

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;

    public ConsoleWebConfiguration(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Bean
    public FilterRegistrationBean<ConsoleServiceTokenFilter> consoleServiceTokenFilter() {
        FilterRegistrationBean<ConsoleServiceTokenFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new ConsoleServiceTokenFilter(properties, objectMapper));
        registration.setName("consoleServiceTokenFilter");
        registration.addUrlPatterns("/api/console/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> origins = properties.allowedOriginList();
        if (origins.isEmpty()) {
            return;
        }
        registry.addMapping("/api/**")
                .allowedOrigins(origins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders(CORS_ALLOWED_HEADERS)
                .exposedHeaders("X-Trace-Id")
                .allowCredentials(false)
                .maxAge(3600);
        registry.addMapping("/v1/**")
                .allowedOrigins(origins.toArray(String[]::new))
                .allowedMethods("POST", "OPTIONS")
                .allowedHeaders("Authorization", "Content-Type", "Accept", "X-Trace-Id")
                .exposedHeaders("X-Trace-Id")
                .allowCredentials(false)
                .maxAge(3600);
    }
}
