-- JN Harness V1 基础表结构（与 H2 MySQL 模式及 MySQL 8 兼容）

CREATE TABLE IF NOT EXISTS audit_record (
    id            VARCHAR(64) PRIMARY KEY,
    execution_id  VARCHAR(64)  NOT NULL,
    tenant_id     VARCHAR(64)  NOT NULL,
    user_id       VARCHAR(64),
    agent_id      VARCHAR(64),
    trace_id      VARCHAR(64),
    category      VARCHAR(32)  NOT NULL,
    logical_model VARCHAR(64),
    actual_model  VARCHAR(64),
    summary       VARCHAR(1024),
    detail        CLOB,
    evidence_ids  CLOB,
    approver      VARCHAR(64),
    approval_decision VARCHAR(32),
    conclusion    CLOB,
    ts            TIMESTAMP    NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_execution ON audit_record (execution_id);
CREATE INDEX IF NOT EXISTS idx_audit_tenant ON audit_record (tenant_id, ts);

CREATE TABLE IF NOT EXISTS execution_record (
    execution_id  VARCHAR(64) PRIMARY KEY,
    tenant_id     VARCHAR(64) NOT NULL,
    session_id    VARCHAR(64),
    agent_id      VARCHAR(64) NOT NULL,
    user_id       VARCHAR(64),
    trace_id      VARCHAR(64),
    status        VARCHAR(32) NOT NULL,
    reason        VARCHAR(512),
    iterations    INT DEFAULT 0,
    conclusion    CLOB,
    trajectory    CLOB,
    created_at    TIMESTAMP NOT NULL,
    finished_at   TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_execution_tenant ON execution_record (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS session_record (
    session_id    VARCHAR(64) PRIMARY KEY,
    tenant_id     VARCHAR(64) NOT NULL,
    user_id       VARCHAR(64),
    agent_id      VARCHAR(64),
    state         VARCHAR(32) NOT NULL,
    execution_state VARCHAR(32) NOT NULL,
    active_execution_id VARCHAR(64),
    last_command_seq BIGINT DEFAULT 0,
    created_at    TIMESTAMP NOT NULL,
    updated_at    TIMESTAMP NOT NULL,
    expires_at    TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_session_tenant ON session_record (tenant_id, state);

CREATE TABLE IF NOT EXISTS command_record (
    command_id    VARCHAR(64) PRIMARY KEY,
    session_id    VARCHAR(64) NOT NULL,
    tenant_id     VARCHAR(64) NOT NULL,
    payload       CLOB,
    state         VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(128),
    seq           BIGINT DEFAULT 0,
    created_at    TIMESTAMP NOT NULL,
    updated_at    TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_command_session ON command_record (session_id, seq);

CREATE TABLE IF NOT EXISTS memory_record (
    id            VARCHAR(64) PRIMARY KEY,
    tenant_id     VARCHAR(64) NOT NULL,
    session_id    VARCHAR(64),
    layer         VARCHAR(8)  NOT NULL,
    type          VARCHAR(32) NOT NULL,
    domain        VARCHAR(64),
    classification VARCHAR(16),
    content       CLOB NOT NULL,
    attributes    CLOB,
    source_session_id VARCHAR(64),
    confidence    DOUBLE DEFAULT 1.0,
    superseded    BOOLEAN DEFAULT FALSE,
    fingerprint   VARCHAR(128),
    created_at    TIMESTAMP NOT NULL,
    expires_at    TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_memory_tenant_layer ON memory_record (tenant_id, layer);

CREATE TABLE IF NOT EXISTS skill_definition (
    ref           VARCHAR(128) PRIMARY KEY,
    skill_id      VARCHAR(64) NOT NULL,
    version       INT NOT NULL,
    domain        VARCHAR(64) NOT NULL,
    name          VARCHAR(128) NOT NULL,
    description   CLOB,
    content       CLOB,
    content_hash  VARCHAR(64) NOT NULL,
    required_permissions CLOB,
    enabled       BOOLEAN DEFAULT TRUE,
    created_at    TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_skill_id ON skill_definition (skill_id, version);

CREATE TABLE IF NOT EXISTS approval_task (
    task_id       VARCHAR(64) PRIMARY KEY,
    execution_id  VARCHAR(64) NOT NULL,
    tenant_id     VARCHAR(64) NOT NULL,
    agent_id      VARCHAR(64),
    tool_id       VARCHAR(64) NOT NULL,
    params        CLOB,
    reason        VARCHAR(1024),
    status        VARCHAR(32) NOT NULL,
    approver      VARCHAR(64),
    created_at    TIMESTAMP NOT NULL,
    expires_at    TIMESTAMP NOT NULL,
    resolved_at   TIMESTAMP
);

CREATE TABLE IF NOT EXISTS evaluation_task (
    task_id       VARCHAR(64) PRIMARY KEY,
    layer         VARCHAR(16) NOT NULL,
    agent_id      VARCHAR(64),
    change_id     VARCHAR(64),
    dataset_version_id VARCHAR(64) NOT NULL,
    status        VARCHAR(32) NOT NULL,
    duration_ms   BIGINT DEFAULT 0,
    failure_stage VARCHAR(64),
    reason        CLOB,
    metrics       CLOB,
    created_at    TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS evaluation_report (
    report_id     VARCHAR(64) PRIMARY KEY,
    task_id       VARCHAR(64) NOT NULL,
    layer         VARCHAR(16) NOT NULL,
    agent_id      VARCHAR(64),
    dataset_version_id VARCHAR(64) NOT NULL,
    metrics       CLOB,
    failed_cases  CLOB,
    passed        BOOLEAN NOT NULL,
    blocked       BOOLEAN NOT NULL,
    created_at    TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS policy_snapshot (
    snapshot_id   VARCHAR(64) PRIMARY KEY,
    version       BIGINT NOT NULL,
    content       CLOB NOT NULL,
    signature     VARCHAR(256) NOT NULL,
    loaded_at     TIMESTAMP NOT NULL
);
