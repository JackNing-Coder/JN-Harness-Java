package com.jn.harness.app.console.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.List;

/**
 * 控制台适配层配置：可选服务令牌、允许的跨域来源与演示租户标识。
 * 配置为空的服务令牌时允许匿名访问，便于 local 演示。
 */
@ConfigurationProperties(prefix = "harness.console")
public class ConsoleProperties {

    /** 控制台访问令牌，映射环境变量 HARNESS_SERVICE_TOKEN；为空时不校验。 */
    private String serviceToken = "";

    /** 允许的跨域来源，逗号分隔；为空时不注册 CORS 规则。 */
    private String allowedOrigins = "http://localhost:5173,http://127.0.0.1:5173";

    /** 默认演示租户标识。 */
    private String demoTenant = "demo-tenant";

    /** 用户自定义大模型配置的本地 JSON 持久化文件；为空时回退系统临时目录默认路径。 */
    private String modelConfigFile = "";

    /** 平台默认调用模式（stub / openai-compatible）的本地 JSON 持久化文件；为空时回退系统临时目录默认路径。 */
    private String llmModeFile = "";

    /** 演示数据初始化标记（按租户首次初始化快照）的本地 JSON 持久化文件；为空时回退系统临时目录默认路径。 */
    private String demoSeedFile = "";

    public String getServiceToken() {
        return serviceToken;
    }

    public void setServiceToken(String serviceToken) {
        this.serviceToken = serviceToken == null ? "" : serviceToken;
    }

    public String getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(String allowedOrigins) {
        this.allowedOrigins = allowedOrigins == null ? "" : allowedOrigins;
    }

    public String getDemoTenant() {
        return demoTenant;
    }

    public void setDemoTenant(String demoTenant) {
        this.demoTenant = demoTenant == null ? "" : demoTenant;
    }

    public String getModelConfigFile() {
        return modelConfigFile;
    }

    public void setModelConfigFile(String modelConfigFile) {
        this.modelConfigFile = modelConfigFile == null ? "" : modelConfigFile;
    }

    public String getLlmModeFile() {
        return llmModeFile;
    }

    public void setLlmModeFile(String llmModeFile) {
        this.llmModeFile = llmModeFile == null ? "" : llmModeFile;
    }

    public String getDemoSeedFile() {
        return demoSeedFile;
    }

    public void setDemoSeedFile(String demoSeedFile) {
        this.demoSeedFile = demoSeedFile == null ? "" : demoSeedFile;
    }

    /** 是否启用了服务令牌校验。 */
    public boolean serviceTokenEnabled() {
        return !serviceTokenValue().isEmpty();
    }

    /** 去除首尾空白后的服务令牌值。 */
    public String serviceTokenValue() {
        return serviceToken == null ? "" : serviceToken.trim();
    }

    /** 解析后的跨域来源列表（去除空白项）。 */
    public List<String> allowedOriginList() {
        if (allowedOrigins == null || allowedOrigins.isBlank()) {
            return List.of();
        }
        return Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .toList();
    }

    /** 演示租户标识，缺省回退 demo-tenant。 */
    public String demoTenantValue() {
        return demoTenant == null || demoTenant.isBlank() ? "demo-tenant" : demoTenant.trim();
    }

    /** 用户自定义大模型配置持久化文件路径，缺省回退系统临时目录下的演示路径。 */
    public String modelConfigFileValue() {
        if (modelConfigFile == null || modelConfigFile.isBlank()) {
            return System.getProperty("java.io.tmpdir") + "/jn-harness-local/console-model-configs.json";
        }
        return modelConfigFile.trim();
    }

    /** 平台默认调用模式持久化文件路径，缺省回退系统临时目录下的演示路径。 */
    public String llmModeFileValue() {
        if (llmModeFile == null || llmModeFile.isBlank()) {
            return System.getProperty("java.io.tmpdir") + "/jn-harness-local/console-llm-mode.json";
        }
        return llmModeFile.trim();
    }

    /** 演示数据初始化标记持久化文件路径，缺省回退系统临时目录下的演示路径。 */
    public String demoSeedFileValue() {
        if (demoSeedFile == null || demoSeedFile.isBlank()) {
            return System.getProperty("java.io.tmpdir") + "/jn-harness-local/console-demo-seeds.json";
        }
        return demoSeedFile.trim();
    }
}
