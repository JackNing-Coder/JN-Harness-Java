package com.jn.harness.memory.service;

import java.time.Instant;
import java.util.List;

/** 单次夜间记忆提炼运行结果：消费的日速记、新增/移除记忆标识与全部判决记录。 */
public record DreamingRunResult(
        int notesProcessed,
        List<String> processedNoteIds,
        List<String> createdMemoryIds,
        List<String> removedMemoryIds,
        List<DreamingDecision> decisions,
        Instant executedAt) {

    public DreamingRunResult {
        processedNoteIds = processedNoteIds == null ? List.of() : List.copyOf(processedNoteIds);
        createdMemoryIds = createdMemoryIds == null ? List.of() : List.copyOf(createdMemoryIds);
        removedMemoryIds = removedMemoryIds == null ? List.of() : List.copyOf(removedMemoryIds);
        decisions = decisions == null ? List.of() : List.copyOf(decisions);
        executedAt = executedAt == null ? Instant.now() : executedAt;
    }

    public int addedCount() {
        return createdMemoryIds.size();
    }

    public int removedCount() {
        return removedMemoryIds.size();
    }

    public long skippedCount() {
        return decisions.stream().filter(d -> d.decision().action() == ConflictAction.SKIP).count();
    }
}
