package com.jn.harness.llm.standalone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * LLM 网关独立启动类：以独立进程方式提供多租户网关能力（默认端口 8081），
 * 与模块化单体 harness-app 相互独立、可按需拆分部署。
 */
@SpringBootApplication
public class LlmGatewayApplication {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(LlmGatewayApplication.class);
        application.setDefaultProperties(Map.<String, Object>of(
                "server.port", "8081",
                "spring.application.name", "harness-llm-gateway"));
        application.run(args);
    }
}
