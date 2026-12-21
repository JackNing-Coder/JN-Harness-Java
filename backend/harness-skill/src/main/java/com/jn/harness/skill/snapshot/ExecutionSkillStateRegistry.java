package com.jn.harness.skill.snapshot;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 执行期技能状态注册表：以 executionId 为键绑定执行开始时的技能快照，
 * 确保进行中的执行在技能动态刷新后仍使用原快照，不出现混合版本。
 */
public class ExecutionSkillStateRegistry {

    private final Map<String, SkillSnapshot> bound = new ConcurrentHashMap<>();

    /** 为执行绑定技能快照；同一执行重复绑定时保留首次绑定的快照。 */
    public SkillSnapshot bind(String executionId, SkillSnapshot snapshot) {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "绑定技能快照缺少执行标识",
                    Map.<String, Object>of("field", "executionId"));
        }
        if (snapshot == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "绑定技能快照不能为空",
                    Map.<String, Object>of("field", "snapshot"));
        }
        String key = executionId.trim();
        SkillSnapshot existing = bound.putIfAbsent(key, snapshot);
        return existing == null ? snapshot : existing;
    }

    public Optional<SkillSnapshot> snapshotFor(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(bound.get(executionId.trim()));
    }

    /** 执行结束后释放快照绑定，返回是否存在绑定。 */
    public boolean release(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return false;
        }
        return bound.remove(executionId.trim()) != null;
    }

    public int activeCount() {
        return bound.size();
    }

    public void clear() {
        bound.clear();
    }
}
