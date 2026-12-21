package com.jn.harness.app.console.dto;

import com.jn.harness.governance.model.AccessRule;
import com.jn.harness.governance.policy.PolicyDocument;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 当前生效策略包视图：版本、黑名单、访问规则、参数约束与加载告警。 */
public record GovernancePolicyDto(
        long version,
        Set<String> blacklist,
        List<RuleDto> rules,
        Set<String> forbiddenParams,
        Map<String, Long> maxNumericParams,
        List<String> forbiddenPatterns,
        List<String> alerts) {

    public GovernancePolicyDto {
        blacklist = blacklist == null ? Set.of() : Set.copyOf(blacklist);
        rules = rules == null ? List.of() : List.copyOf(rules);
        forbiddenParams = forbiddenParams == null ? Set.of() : Set.copyOf(forbiddenParams);
        maxNumericParams = maxNumericParams == null ? Map.of() : Map.copyOf(maxNumericParams);
        forbiddenPatterns = forbiddenPatterns == null ? List.of() : List.copyOf(forbiddenPatterns);
        alerts = alerts == null ? List.of() : List.copyOf(alerts);
    }

    public static GovernancePolicyDto from(PolicyDocument document, List<String> alerts) {
        if (document == null) {
            return new GovernancePolicyDto(0L, Set.of(), List.of(), Set.of(), Map.of(), List.of(), alerts);
        }
        List<RuleDto> ruleDtos = document.rules().stream().map(RuleDto::from).toList();
        return new GovernancePolicyDto(document.version(), document.blacklist(), ruleDtos,
                document.forbiddenParams(), document.maxNumericParams(), document.forbiddenPatterns(), alerts);
    }

    /** 策略访问规则视图。 */
    public record RuleDto(
            String id,
            String effect,
            Set<String> roles,
            Set<String> riskLevels,
            Set<String> tools,
            Integer maxDepth,
            Integer minDepth) {

        public static RuleDto from(AccessRule rule) {
            if (rule == null) {
                return null;
            }
            return new RuleDto(rule.id(),
                    rule.effect() == null ? null : rule.effect().name(),
                    names(rule.roles()),
                    names(rule.riskLevels()),
                    rule.tools(),
                    rule.maxDepth(),
                    rule.minDepth());
        }

        private static <E extends Enum<E>> Set<String> names(Set<E> values) {
            if (values == null || values.isEmpty()) {
                return Set.of();
            }
            return values.stream().map(Enum::name).sorted()
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
    }
}
