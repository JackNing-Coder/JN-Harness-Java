package com.jn.harness.session.model;

/** 会话历史消息。 */
public record SessionHistoryMessage(String role, String content) {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";
    public static final String ROLE_SYSTEM = "system";

    public static SessionHistoryMessage user(String content) {
        return new SessionHistoryMessage(ROLE_USER, content == null ? "" : content);
    }

    public static SessionHistoryMessage assistant(String content) {
        return new SessionHistoryMessage(ROLE_ASSISTANT, content == null ? "" : content);
    }

    public static SessionHistoryMessage system(String content) {
        return new SessionHistoryMessage(ROLE_SYSTEM, content == null ? "" : content);
    }
}
