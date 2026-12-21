package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.model.MemoryRecord;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话闲置速记服务：跟踪会话近期对话与最后活跃时间，当会话持续闲置达到阈值
 * 自动生成一条 L1 日速记（记录来源会话标识与来源上下文），同一闲置周期不重复生成。
 */
public class SessionIdleNoteService {

    public static final Duration DEFAULT_IDLE_THRESHOLD = Duration.ofMinutes(30);
    public static final String SOURCE_IDLE_NOTE = "idle_note";

    private static final int MAX_RECENT_MESSAGES = 20;
    private static final int MAX_NOTE_MESSAGES = 6;
    private static final int MAX_NOTE_LENGTH = 1000;

    private final MemoryService memoryService;
    private final Clock clock;
    private final Duration idleThreshold;
    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();

    public SessionIdleNoteService(MemoryService memoryService) {
        this(memoryService, memoryService == null ? Clock.systemUTC() : memoryService.clock(),
                DEFAULT_IDLE_THRESHOLD);
    }

    public SessionIdleNoteService(MemoryService memoryService, Duration idleThreshold) {
        this(memoryService, memoryService == null ? Clock.systemUTC() : memoryService.clock(), idleThreshold);
    }

    public SessionIdleNoteService(MemoryService memoryService, Clock clock, Duration idleThreshold) {
        if (memoryService == null) {
            throw new IllegalArgumentException("会话闲置速记服务缺少记忆服务");
        }
        this.memoryService = memoryService;
        this.clock = clock == null ? memoryService.clock() : clock;
        this.idleThreshold = idleThreshold == null || idleThreshold.isNegative() || idleThreshold.isZero()
                ? DEFAULT_IDLE_THRESHOLD : idleThreshold;
    }

    public Duration idleThreshold() {
        return idleThreshold;
    }

    /** 记录一条会话消息并刷新最后活跃时间，标记该会话在闲置后需要生成新的日速记。 */
    public void recordActivity(String tenantId, String sessionId, String domain, String role, String content) {
        requireText(tenantId, "tenantId", "会话活跃记录缺少租户标识");
        requireText(sessionId, "sessionId", "会话活跃记录缺少会话标识");
        requireText(content, "content", "会话活跃记录缺少消息内容");
        String effectiveRole = role == null || role.isBlank() ? "user" : role.trim();
        String effectiveDomain = domain == null || domain.isBlank()
                ? MemoryService.DEFAULT_DOMAIN : domain.trim();
        String key = key(tenantId.trim(), sessionId.trim());
        SessionState state = sessions.computeIfAbsent(key,
                ignored -> new SessionState(tenantId.trim(), sessionId.trim(), effectiveDomain));
        synchronized (state) {
            state.domain = effectiveDomain;
            state.messages.add(new SessionMessage(effectiveRole, content.trim()));
            while (state.messages.size() > MAX_RECENT_MESSAGES) {
                state.messages.remove(0);
            }
            state.lastActiveAt = clock.instant();
            state.pendingActivity = true;
        }
    }

    /** 基于当前时钟扫描所有达到闲置阈值的会话并生成 L1 日速记。 */
    public List<MemoryRecord> generateIdleNotes() {
        return generateIdleNotes(clock.instant());
    }

    /** 扫描所有达到闲置阈值且自上次速记后有新消息的会话，生成 L1 日速记并返回。 */
    public List<MemoryRecord> generateIdleNotes(Instant now) {
        Instant effectiveNow = now == null ? clock.instant() : now;
        List<String> keys = new ArrayList<>(sessions.keySet());
        keys.sort(Comparator.naturalOrder());
        List<MemoryRecord> generated = new ArrayList<>();
        for (String key : keys) {
            SessionState state = sessions.get(key);
            if (state == null) {
                continue;
            }
            synchronized (state) {
                if (!state.pendingActivity || state.lastActiveAt == null || state.messages.isEmpty()) {
                    continue;
                }
                Instant idleSince = state.lastActiveAt.plus(idleThreshold);
                if (effectiveNow.isBefore(idleSince)) {
                    continue;
                }
                MemoryRecord note = memoryService.appendDailyNote(state.tenantId, state.sessionId, state.domain,
                        buildNoteContent(state), SOURCE_IDLE_NOTE, state.sessionId, buildMetadata(state));
                state.pendingActivity = false;
                state.lastNoteAt = effectiveNow;
                state.lastMemoryId = note.memoryId();
                generated.add(note);
            }
        }
        return List.copyOf(generated);
    }

    private static String buildNoteContent(SessionState state) {
        int total = state.messages.size();
        int fromIndex = Math.max(0, total - MAX_NOTE_MESSAGES);
        StringBuilder builder = new StringBuilder();
        builder.append("会话 ").append(state.sessionId).append(" 闲置自动速记（共 ")
                .append(total).append(" 条消息）：");
        for (int i = fromIndex; i < total; i++) {
            SessionMessage message = state.messages.get(i);
            builder.append('\n').append(message.role()).append(": ").append(message.content());
        }
        String content = builder.toString();
        if (content.length() > MAX_NOTE_LENGTH) {
            content = content.substring(0, MAX_NOTE_LENGTH);
        }
        return content;
    }

    private Map<String, Object> buildMetadata(SessionState state) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("sessionId", state.sessionId);
        metadata.put("lastActiveAt", state.lastActiveAt.toString());
        metadata.put("messageCount", state.messages.size());
        metadata.put("idleThresholdSeconds", idleThreshold.toSeconds());
        return metadata;
    }

    private static String key(String tenantId, String sessionId) {
        return tenantId + "\u0000" + sessionId;
    }

    private static void requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
    }

    private record SessionMessage(String role, String content) {
    }

    private static final class SessionState {
        private final String tenantId;
        private final String sessionId;
        private String domain;
        private final List<SessionMessage> messages = new ArrayList<>();
        private Instant lastActiveAt;
        private Instant lastNoteAt;
        private String lastMemoryId;
        private boolean pendingActivity;

        private SessionState(String tenantId, String sessionId, String domain) {
            this.tenantId = tenantId;
            this.sessionId = sessionId;
            this.domain = domain;
        }
    }
}
