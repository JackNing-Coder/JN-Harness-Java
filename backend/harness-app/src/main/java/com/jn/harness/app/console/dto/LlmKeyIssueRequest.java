package com.jn.harness.app.console.dto;

import java.util.List;

/** 虚拟 Key 签发请求：可选限制允许访问的逻辑模型集合，缺省为通配符 *。 */
public record LlmKeyIssueRequest(List<String> allowedLogicalModels) {
}
