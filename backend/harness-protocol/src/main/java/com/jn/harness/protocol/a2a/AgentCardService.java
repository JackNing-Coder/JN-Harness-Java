package com.jn.harness.protocol.a2a;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A2A Agent Card 服务：基于垂直 Agent 目录为租户输出可用 Agent 的能力名片。 */
public class AgentCardService {

    public static final String CARD_VERSION = "1.0.0";
    public static final String TASK_ENDPOINT_PATH = "/api/protocol/a2a/tasks";

    private final AgentCatalog catalog;

    public AgentCardService(AgentCatalog catalog) {
        if (catalog == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent Card 服务缺少 Agent 目录");
        }
        this.catalog = catalog;
    }

    public AgentCard card(String tenantId, String agentId) {
        return card(tenantId, agentId, null);
    }

    public AgentCard card(String tenantId, String agentId, String baseUrl) {
        AgentDefinition definition = catalog.require(tenantId, agentId);
        String base = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        String endpoint = base.isEmpty() ? TASK_ENDPOINT_PATH : base + TASK_ENDPOINT_PATH;
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("protocol", "a2a");
        capabilities.put("taskSend", true);
        capabilities.put("taskQuery", true);
        capabilities.put("streaming", false);
        capabilities.put("permissionDecay", true);
        return new AgentCard(definition.agentId(), definition.displayName(), definition.description(),
                definition.domain(), CARD_VERSION, definition.logicalModel(),
                definition.skillDomains(), definition.tools(), capabilities, endpoint);
    }

    public List<AgentCard> cards(String tenantId) {
        return cards(tenantId, null);
    }

    public List<AgentCard> cards(String tenantId, String baseUrl) {
        List<AgentCard> cards = new ArrayList<>();
        for (AgentDefinition definition : catalog.listForTenant(tenantId)) {
            cards.add(card(tenantId, definition.agentId(), baseUrl));
        }
        return List.copyOf(cards);
    }

    /** 租户级 A2A 发现文档：列出当前租户可用 Agent 名片。 */
    public Map<String, Object> discovery(String tenantId, String baseUrl) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tenantId", tenantId);
        result.put("agents", cards(tenantId, baseUrl));
        return result;
    }
}
