package com.jn.harness.memory.port;

import com.jn.harness.memory.model.MemoryCandidate;
import com.jn.harness.memory.model.MemoryRecord;

import java.util.List;

/**
 * 夜间记忆提炼模型端口：由外部 LLM 网关或本地兜底实现提供，
 * 抽取候选与冲突判决均返回结构化 JSON 字符串；返回空或非法输出时由 ConflictResolver 走确定性退化规则。
 */
public interface MemoryReflectionModel {

    /** 从 L1 日速记抽取候选原子记忆，期望 JSON：{"candidates":[{content,type,classification,confidence,replacementOf?}]}。 */
    String extractCandidates(String tenantId, String domain, String noteContent, List<MemoryRecord> existingMemories);

    /** 对候选与已有记忆做冲突判决，期望 JSON：{"action":"ADD|REMOVE|SKIP","targetMemoryId":"...","confidence":0.9,"rationale":"..."}。 */
    String decideConflict(String tenantId, String domain, MemoryCandidate candidate, List<MemoryRecord> existingMemories);

    /** 不可用模型：始终返回空字符串，强制所有判决走确定性退化规则。 */
    static MemoryReflectionModel unavailable() {
        return new MemoryReflectionModel() {
            @Override
            public String extractCandidates(String tenantId, String domain, String noteContent,
                                            List<MemoryRecord> existingMemories) {
                return "";
            }

            @Override
            public String decideConflict(String tenantId, String domain, MemoryCandidate candidate,
                                         List<MemoryRecord> existingMemories) {
                return "";
            }
        };
    }
}
