package com.jn.harness.skill.model;

/** 技能市场检索条件：可选关键词、业务域筛选与调用方租户（用于灰度可见性判定）。 */
public record SkillMarketplaceQuery(String keyword, String domain, String tenantId) {

    public SkillMarketplaceQuery {
        keyword = trimToNull(keyword);
        domain = trimToNull(domain);
        tenantId = trimToNull(tenantId);
    }

    public static SkillMarketplaceQuery of(String keyword, String domain, String tenantId) {
        return new SkillMarketplaceQuery(keyword, domain, tenantId);
    }

    public static SkillMarketplaceQuery empty() {
        return new SkillMarketplaceQuery(null, null, null);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
