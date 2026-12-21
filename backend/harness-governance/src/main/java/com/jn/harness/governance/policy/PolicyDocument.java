package com.jn.harness.governance.policy;

import com.jn.harness.governance.model.AccessRule;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 签名策略包内容：黑名单、访问规则、参数约束与禁止模式。 */
public record PolicyDocument(
        long version,
        Set<String> blacklist,
        List<AccessRule> rules,
        Set<String> forbiddenParams,
        Map<String, Long> maxNumericParams,
        List<String> forbiddenPatterns) {

    public PolicyDocument {
        blacklist = blacklist == null ? Set.of() : Set.copyOf(blacklist);
        rules = rules == null ? List.of() : List.copyOf(rules);
        forbiddenParams = forbiddenParams == null ? Set.of() : Set.copyOf(forbiddenParams);
        maxNumericParams = maxNumericParams == null ? Map.of() : Map.copyOf(maxNumericParams);
        forbiddenPatterns = forbiddenPatterns == null ? List.of() : List.copyOf(forbiddenPatterns);
    }
}
