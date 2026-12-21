# JN-Harness-Java

> 基于 JDK 21 + Spring Boot 3.5 + Spring Cloud Alibaba 的多模块 Maven 工程，落地“五层治理平台 + Agent Loop 引擎”的统一 Agent Harness 运行时底座：把鉴权、模型路由、工具治理、记忆、技能、会话、协议接入、评测与可观测收敛为一份实现，以模型自主驱动替代硬编码 Workflow。

---

## 1. 设计思路

### 1.1 核心原则

| 原则 | 落地方式 |
| --- | --- |
| 判定唯一 | 编排面与执行网关共享同一个 `DecideKernel` 八环短路流水线，经 `GovernanceFacade` 的 `VISIBILITY` / `DELEGATION` / `ENFORCE` 三种 phase 输出一致口径，仅强执行 phase 签发一次性凭据 |
| 模型无关 | Agent 与业务代码只引用逻辑模型名（如 `report-gen`、`rag-chat`），由 L4 网关完成虚拟 Key 鉴权、逻辑模型解析、场景分流、降级与计量 |
| 工具可插拔 | 工具以 `ToolDefinition`（风险 L0–L3 + 九元护栏）注册到 `AgentToolRegistry`，L3 仅计划输出；`onActing` 阶段统一做可见性裁剪、治理判定与凭据核销 |
| 模型自主驱动 | `AgentLoop` 以“规划 → 模型调用 → 工具决策/调用 → 观察 → 结论”ReAct 循环推进，Agent 配置只提供逻辑模型、提示词、技能域与工具集，不写固定步骤 |
| 双 Profile 兜底 | `local` 使用 H2 / 内存 / 本地文件 / 确定性模型桩，一条命令即可启动与演示；`prod` 通过环境变量接入 MySQL / Redis / RabbitMQ / Milvus / Neo4j / ClickHouse / MinIO / Nacos 与真实大模型；两者共享同一套端口接口与业务代码 |
| 全链路可观测 | 每个请求/执行携带 `trace_id`，贯穿 Agent Loop、工具治理、A2A/MCP 子调用，形成 span 树、只追加审计链、脱敏结构化日志与指标告警 |

### 1.2 总体架构

> 总体架构按职责拆分为五张子图：**1-A 接入层与启动器 → 1-B Agent Loop 引擎与 Middleware 链（含 L4 LLM 网关）→ 1-C 权限子系统与工具治理 → 1-D L1 平台能力层 → 1-E L3 评测、L5 观测与基础设施适配层**。子图中虚线边框节点表示跨图衔接（指向承载该节点的子图），箭头关系与原总体架构图保持一致。

#### 图 1-A：接入层与启动器

> **衔接说明（图 1-A → 图 1-B / 1-D / 1-E）**：请求经 REST 或协议层进入 `harness-app` 后装配到 Agent Loop 引擎（图 1-B）、会话调度（图 1-D）、质量评测与公共内核/基础设施（图 1-E）；独立 LLM 网关入口直接转发至 L4 网关（图 1-B）。

```mermaid
flowchart TD
    CALLER["调用方 / 工作台 / 外部 Agent"]

    subgraph ENTRY["接入层"]
        REST["REST /api/agents/executions"]
        PROTO["协议层 MCP / A2A / AG-UI / SSE"]
        GW["独立 LLM 网关 /v1/chat/completions"]
    end

    subgraph APP["harness-app 装配与 API"]
        START["HarnessApplication<br/>config/*Configuration / LocalDemoRunner"]
    end

    LOOP_REF(["Agent Loop 引擎<br/>（见图 1-B）"])
    LLM_REF(["L4 多租户 LLM 网关<br/>（见图 1-B）"])
    SESSION_REF(["会话调度<br/>（见图 1-D）"])
    EVAL_REF(["L3 质量评测<br/>（见图 1-E）"])
    COMMON_REF(["公共内核<br/>（见图 1-E）"])
    INFRA_REF(["基础设施适配<br/>（见图 1-E）"])

    CALLER --> REST --> START
    CALLER --> PROTO --> START
    CALLER --> GW --> LLM_REF
    START --> LOOP_REF
    START --> SESSION_REF
    START --> EVAL_REF
    START --> COMMON_REF
    START --> INFRA_REF

    classDef ref fill:#f6f6f6,stroke:#8c8c8c,stroke-dasharray:4 4,color:#555;
    class LOOP_REF,LLM_REF,SESSION_REF,EVAL_REF,COMMON_REF,INFRA_REF ref;
```

#### 图 1-B：Agent Loop 引擎与 Middleware 链

> **衔接说明（图 1-A → 图 1-B → 图 1-C / 1-D / 1-E）**：`AgentLoop` 驱动六钩子 `MiddlewareChain` 向外联动：工具治理走图 1-C，记忆与技能注入走图 1-D，逻辑模型调用与上游网关入口汇入 L4 `LlmGatewayService`，评测执行与运行观测走图 1-E。

```mermaid
flowchart TD
    subgraph ENGINE["Agent Loop 引擎 harness-agent-runtime"]
        LOOP["ReAct 迭代循环<br/>Plan → Model → Tool → Observe"]
        MW["MiddlewareChain 六钩子<br/>记忆注入 / 技能注入 / 工具治理"]
        CATALOG["AgentCatalog 六类垂直 Agent"]
    end

    subgraph L4["L4 多租户 LLM 网关 harness-llm-gateway"]
        LLM["LlmGatewayService<br/>Key / 路由 / 配额 / 语义缓存 / 计量"]
    end

    GW_REF(["独立 LLM 网关入口<br/>（见图 1-A）"])
    FACADE_REF(["GovernanceFacade<br/>（见图 1-C）"])
    MEM_REF(["harness-memory<br/>分层记忆（见图 1-D）"])
    SKILL_REF(["harness-skill<br/>技能子系统（见图 1-D）"])
    EVAL_REF(["L3 质量评测<br/>（见图 1-E）"])
    OBS_REF(["L5 可观测<br/>（见图 1-E）"])

    LOOP --> MW
    LOOP --> CATALOG
    LOOP -->|"逻辑模型"| LLM
    GW_REF --> LLM
    MW -->|"工具治理"| FACADE_REF
    MW --> MEM_REF
    MW --> SKILL_REF
    EVAL_REF --> LOOP
    LOOP --> OBS_REF
    LLM --> OBS_REF

    classDef ref fill:#f6f6f6,stroke:#8c8c8c,stroke-dasharray:4 4,color:#555;
    class GW_REF,FACADE_REF,MEM_REF,SKILL_REF,EVAL_REF,OBS_REF ref;
```

#### 图 1-C：权限子系统与工具治理

> **衔接说明（图 1-B → 图 1-C → 图 1-D / 1-E）**：`MiddlewareChain` 在工具治理中调用 `GovernanceFacade`，经 `DecideKernel` 八环短路判定、`CredentialService` 签发一次性凭据、`ExecutionGateway` 核销后触达 L1 下游能力（图 1-D），并上报观测（图 1-E）。

```mermaid
flowchart TD
    subgraph GOV["权限子系统 harness-governance"]
        FACADE["GovernanceFacade"]
        KERNEL["DecideKernel 八环短路"]
        CRED["CredentialService 一次性凭据"]
        EXEC["ExecutionGateway"]
    end

    MW_REF(["MiddlewareChain<br/>（见图 1-B）"])
    KNOW_REF(["harness-knowledge<br/>知识中枢（见图 1-D）"])
    SANDBOX_REF(["harness-sandbox<br/>沙箱执行（见图 1-D）"])
    OBS_REF(["L5 可观测<br/>（见图 1-E）"])

    MW_REF -->|"工具治理"| FACADE
    FACADE --> KERNEL
    KERNEL --> CRED
    FACADE --> EXEC
    EXEC --> KNOW_REF
    EXEC --> SANDBOX_REF
    EXEC --> OBS_REF

    classDef ref fill:#f6f6f6,stroke:#8c8c8c,stroke-dasharray:4 4,color:#555;
    class MW_REF,KNOW_REF,SANDBOX_REF,OBS_REF ref;
```

#### 图 1-D：L1 平台能力层

> **衔接说明（图 1-A / 1-B / 1-C → 图 1-D）**：L1 五个模块之间无直接调用连线，只通过对方 facade 接口或 `harness-common` 领域事件协作；调用入口分别来自启动器装配（会话）、Middleware 注入（记忆 / 技能）与治理网关执行（知识 / 沙箱）。

```mermaid
flowchart TD
    subgraph L1["L1 平台能力层"]
        KNOW["harness-knowledge 知识中枢"]
        MEM["harness-memory 分层记忆"]
        SKILL["harness-skill 技能子系统"]
        SESSION["harness-session 会话调度"]
        SANDBOX["harness-sandbox 沙箱执行"]
    end

    APP_REF(["APP 启动器<br/>（见图 1-A）"])
    MW_REF(["MiddlewareChain<br/>（见图 1-B）"])
    EXEC_REF(["ExecutionGateway<br/>（见图 1-C）"])

    APP_REF --> SESSION
    MW_REF --> MEM
    MW_REF --> SKILL
    EXEC_REF --> KNOW
    EXEC_REF --> SANDBOX

    classDef ref fill:#f6f6f6,stroke:#8c8c8c,stroke-dasharray:4 4,color:#555;
    class APP_REF,MW_REF,EXEC_REF ref;
```

#### 图 1-E：L3 评测、L5 观测与基础设施适配层

> **衔接说明（图 1-A / 1-B / 1-C → 图 1-E）**：L3 评测反向驱动 Agent Loop 做评测与自动回归；L5 观测汇聚 Loop、LLM 网关与执行网关的运行数据；公共内核与基础设施适配由启动器装配并向各能力模块提供契约与端口实现。

```mermaid
flowchart TD
    subgraph L3["L3 质量评测 harness-evaluation"]
        EVAL["数据集版本 / RAG+Agent 评测 / 门禁基线 / 自动回归"]
    end

    subgraph L5["L5 可观测 harness-observability"]
        OBS["Tracer / Metrics / 审计 / 脱敏日志 / 告警"]
    end

    subgraph BASE["公共内核与基础设施"]
        COMMON["harness-common"]
        INFRA["harness-infrastructure local/prod 端口适配"]
    end

    APP_REF(["APP 启动器<br/>（见图 1-A）"])
    LOOP_REF(["AgentLoop<br/>（见图 1-B）"])
    LLM_REF(["L4 LLM 网关<br/>（见图 1-B）"])
    EXEC_REF(["ExecutionGateway<br/>（见图 1-C）"])

    APP_REF --> EVAL
    APP_REF --> COMMON
    APP_REF --> INFRA
    EVAL --> LOOP_REF
    LOOP_REF --> OBS
    EXEC_REF --> OBS
    LLM_REF --> OBS

    classDef ref fill:#f6f6f6,stroke:#8c8c8c,stroke-dasharray:4 4,color:#555;
    class APP_REF,LOOP_REF,LLM_REF,EXEC_REF ref;
```

### 1.3 一次 Agent 执行的关键链路

1. **接入**：`TraceFilter` 从 `X-Trace-Id` / `X-Tenant-Id` / `X-User-Id` 注入上下文并写入 MDC，MCP / A2A / AG-UI 入口复用同一租户与链路语义。
2. **循环**：`AgentLoop` 每轮检查取消、超时、token 预算与最大迭代次数；模型输出工具调用时进入 `onActing`，否则输出即最终结论。
3. **治理**：`ToolGovernanceMiddleware` 先按 `VISIBILITY` 裁剪模型可见工具，再按 `ENFORCE` 判定：放行则 `ExecutionGateway` 核销 90 秒一次性凭据后调用工具；需审批则挂起等待人工确认；拒绝则将 `errorCode` 作为失败观察反馈给模型。
4. **观测**：全过程输出结构化事件（`EXECUTION_STARTED` / `PLANNING` / `MODEL_REQUEST` / `TOOL_CALL` / `TOOL_RESULT` / `EVIDENCE_REFERENCE` / `APPROVAL_WAITING` / `CONCLUSION` / `EXECUTION_FINISHED` 等）、span 树与只追加审计链。
5. **流式与协议**：SSE / AG-UI 按事件序号推送并支持 `Last-Event-ID` 断线续传；MCP 暴露治理后的工具发现与调用；A2A 以 `decay` 收窄权限并传播链路标识。

---

## 2. 模块职责

| 模块 | 职责 | 关键实现 |
| --- | --- | --- |
| `harness-common` | 公共内核 | `TraceContext`、`ExecutionContext`、`ErrorCode`、领域事件与 `AgentEvent`、幂等与脱敏工具 |
| `harness-infrastructure` | 基础设施端口与 local 适配 | `AtomicStore` / `CachePort` / `KeyValueStore` / `ObjectStorePort` / `QueueStore` 及内存/本地文件实现 |
| `harness-governance` | 权限子系统与 Tool 治理 | `DecideKernel` 八环短路、`GovernanceFacade`、签名策略包、一次性凭据、审批、委派衰减、`ExecutionGateway` |
| `harness-llm-gateway` | 多租户 LLM 网关 | 虚拟 Key、逻辑模型路由与场景分流、语义缓存、RPM/月度 token 配额、计量、重试/熔断/降级、独立启动类 |
| `harness-knowledge` | 知识中枢与平台工具 | 向量/图谱/指标/对象存储端口与 local 适配、入库流水线、统一检索、平台工具封装 |
| `harness-memory` | 分层记忆系统 | L0–L3 存储与混合检索、`DreamingPipeline`、`ConflictResolver`、记忆注入、会话上下文压缩、清理审计报告 |
| `harness-skill` | 技能子系统 | `SkillRegistry` 原子引用、写时复制快照、三级访问拦截、注入与技能市场 |
| `harness-session` | 会话调度 | 会话/执行双状态机、FIFO 命令队列与游标恢复、租约与心跳、`forceEnd` 重入队、并发准入 |
| `harness-sandbox` | 沙箱执行 | 沙箱执行端口、本地受限子进程适配、Docker 沙箱适配与执行审计 |
| `harness-agent-runtime` | Agent Loop 引擎 | `AgentLoop`、`MiddlewareChain`、`AgentCatalog` 六类垂直 Agent、`AgentToolRegistry`、重试策略 |
| `harness-protocol` | 协议接入层 | SSE 推送与续传、MCP Server/Client 与工具导入、A2A Agent Card/任务/链式协同、AG-UI 双向事件桥 |
| `harness-evaluation` | 质量评测与自动回归 | 数据集/用例版本化、`RagEvaluator`/`AgentEvaluator`、报告门禁与基线、变更触发回归、本地异步队列、历史趋势 |
| `harness-observability` | 全链路可观测 | `Tracer`/`TraceQueryService`、`MetricsService`、脱敏结构化日志、只追加 `AuditService`、告警规则引擎 |
| `harness-app` | 装配与 API 入口 | `HarnessApplication`、`web/*Controller`、`config/*Configuration`、`LocalDemoRunner`、Profile 配置与迁移脚本 |
| `scripts` | 一键脚本 | `start-local.ps1/.sh` 启动脚本、`demo.ps1/.sh` 五场景演示脚本 |
| `frontend` | 前端控制台工作台（独立 npm 工程，不纳入 Maven） | Vue 3 + TypeScript + Vite + Pinia + Vue Router + ECharts + Naive UI；概览、八大能力面板（Agent 执行 / 工具治理 / LLM 网关 / 记忆与知识 / 会话调度 / 质量评测 / 可观测 / 协议适配）以及 `/models` 大模型配置与平台默认调用模式；对接 `/api/console/**`、`/api/agents/**`、`/api/protocol/**` 与 `/v1/chat/completions` |

依赖方向：`harness-app → 各能力模块 → harness-common`；能力模块之间只通过 facade 接口或 `harness-common` 领域事件交互，禁止循环依赖。

前端控制台位于 `frontend/`，为独立 npm 子工程，通过 HTTP/SSE 调用后端（默认 API 地址 `http://localhost:8080`），不参与 Maven 构建。共 10 个按需懒加载路由页面：

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/` | 概览 | 运行画像、八大能力域入口、演示数据初始化、10 个预置演示场景触发与结果、场景详情 |
| `/agents` | Agent 执行 | 执行表单（Agent / 输入 / ModelPicker / 最大迭代与 Token 预算）、SSE 事件时间线（断开 / 从头重放 / 断点续传）、历史执行与执行检查器 |
| `/governance` | 工具治理 | 八环判定模拟、工具注册表与策略版本、判定历史、一次性执行凭据签发与核销 |
| `/llm` | LLM 网关 | 网关概览、虚拟 Key 签发、逻辑模型与场景路由、路由解释、对话调试（语义缓存 / 降级 / 计量） |
| `/models` | 大模型配置 | 平台默认调用模式（`stub` / `openai-compatible`）、自定义大模型配置 CRUD、启用 / 停用、测试连接（API Key 仅掩码展示） |
| `/memory` | 记忆与知识 | L0–L3 分层记忆查询、记忆清理与审计报告、知识概览、知识图谱、统一检索 |
| `/sessions` | 会话调度 | 会话列表与创建、会话 / 执行双状态机与时间线、命令队列 / 租约 / 关联执行、提交命令、心跳 / 模拟心跳丢失 / 恢复 / 强制结束 |
| `/evaluation` | 质量评测 | 评测数据集、RAG / Agent 评测任务与报告门禁、基线查询与历史趋势、回归映射、变更回归触发与详情查询 |
| `/observability` | 可观测 | Trace 列表与链路瀑布图、结构化日志、运行指标、指标趋势、审计记录、告警 |
| `/protocol` | 协议适配 | 协议总览与 SSE 统计、MCP 工具发现与调用、A2A Agent Card / 任务 / 链式协同、AG-UI 运行与审批命令、通用 SSE 断线续传演示 |

顶栏提供租户 / 用户 / 角色上下文（默认 `demo-tenant` / `demo-user` / `TENANT_USER`，角色可选 `TENANT_USER`、`TENANT_ADMIN`、`PLATFORM_AUDITOR`）、连接状态徽标、“刷新连接”、“初始化演示数据”与“设置”抽屉（运行时覆盖保存在浏览器 `localStorage` 的 `jn-harness-java.console.overrides` 键）；后端离线时展示离线横幅与重试入口，各面板不白屏。前端详细说明见 [frontend/README.md](./frontend/README.md)。

---

## 3. 快速启动

### 3.1 环境要求

- JDK 21（脚本会按 `JAVA_HOME`、`C:\Java\jdk21`、`C:\Program Files\Java\jdk-21`、`/usr/lib/jvm/java-21-openjdk-amd64` 等路径自动探测）
- Maven 3.9+，且 `mvn` 在 `PATH` 中
- Node.js >= 20 与 npm（`frontend/package.json` 的 `engines.node` 为 `>=20.0.0`；仅调用后端 API 时可不安装）
- 仅运行 `local` profile 时无需任何外部中间件；Docker 仅在 `prod` 沙箱或后续真实中间件接入时需要

### 3.2 一键启动（推荐）

> 说明：`start-local.ps1/.sh` 只负责构建并启动**后端**（`harness-app`，默认 `local` profile、8080 端口），不会启动前端控制台；需要浏览器界面时请保持后端运行，另开一个终端按 3.4 节启动前端。

Windows PowerShell：

```powershell
cd JN-Harness-Java
.\scripts\start-local.ps1                      # 默认构建并以 local profile 启动在 8080 端口
.\scripts\start-local.ps1 -Port 9090 -SkipBuild
```

Linux / macOS：

```bash
cd JN-Harness-Java
./scripts/start-local.sh                       # 默认 8080 端口
./scripts/start-local.sh --port 9090 --skip-build
```

启动成功后可访问健康检查：

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
# {"status":"UP", ...}
```

```bash
curl http://localhost:8080/actuator/health
```

后端就绪后，另开一个终端快速启动前端控制台（详细步骤见 3.4 节）：

```powershell
cd JN-Harness-Java\frontend
npm install
npm run dev                                    # 默认 http://localhost:5173，端口被占用时自动切换
```

```bash
cd JN-Harness-Java/frontend
npm install
npm run dev
```

浏览器访问 `http://localhost:5173`，顶栏显示“后端在线”后点击“初始化演示数据”即可开始使用。

### 3.3 手动构建与启动

```bash
cd JN-Harness-Java/backend
mvn -q -DskipTests package
java -Dfile.encoding=UTF-8 -jar harness-app/target/harness-app-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=local --server.port=8080
```

Windows PowerShell：

```powershell
cd JN-Harness-Java\backend
java "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -jar harness-app\target\harness-app-1.0.0-SNAPSHOT.jar --spring.profiles.active=local --server.port=8080
```

`application.yml` 默认激活 `local` profile，因此省略 `--spring.profiles.active=local` 也可启动。

### 3.4 启动前端控制台

前端控制台位于 `JN-Harness-Java/frontend/`，为独立 npm 工程（不纳入 Maven），技术栈为 Vue 3 + TypeScript + Vite + Pinia + Vue Router + ECharts + Naive UI。

前置条件：

- 已完成 3.2 或 3.3，后端已在 `http://localhost:8080` 以 `local` profile 启动，且 `GET /actuator/health` 返回 `UP`
- Node.js >= 20、npm 可用（可用 `node -v`、`npm -v` 校验）

操作步骤：

1. 进入前端目录并安装依赖（首次或 `package-lock.json` 变更后执行）：

```powershell
cd JN-Harness-Java\frontend
npm install          # 或 npm ci（严格按 package-lock.json 安装）
```

2. （可选）按需创建环境变量文件 `.env.local`（已在 `.gitignore` 中忽略）：

```powershell
Copy-Item .env.example .env.local
```

默认无需任何配置即可连接本机后端：API 地址 `http://localhost:8080`、租户 `demo-tenant`、用户 `demo-user`、角色 `TENANT_USER`。需要修改时在 `.env.local` 中配置（完整变量与优先级见 7.4 节）：

```dotenv
VITE_HARNESS_API_BASE_URL=http://localhost:8080   # 后端地址
VITE_HARNESS_TENANT_ID=demo-tenant                # 默认租户
VITE_HARNESS_USER_ID=demo-user                    # 默认用户
VITE_HARNESS_ROLE=TENANT_USER                     # TENANT_USER / TENANT_ADMIN / PLATFORM_AUDITOR
# VITE_HARNESS_USE_PROXY=true                     # 启用 Vite 同源代理 /api → 后端，规避浏览器 CORS
# VITE_HARNESS_PROXY_TARGET=http://localhost:8080 # 代理目标（默认同 API 地址）
```

3. 启动开发服务器：

```powershell
npm run dev
```

终端会输出本地地址（默认 `http://localhost:5173`）。Vite 默认端口 5173（`strictPort: false`），被占用时会自动切换端口；若切换了端口且未启用代理，需要把新来源加入后端 CORS 允许列表（见下文）。

4. 浏览器访问 `http://localhost:5173`，首次进入时确认：
   - 顶栏右侧连接状态徽标显示“后端在线”；若显示“后端离线”，页面顶部会出现“后端服务未连接”横幅（含启动指引、“重试连接”“打开设置”），各面板以错误态占位、不会白屏。
   - 顶栏默认上下文为租户 `demo-tenant`、用户 `demo-user`、角色 `TENANT_USER`，可直接在顶栏修改，也可点击“设置”在“控制台设置”抽屉中修改 API 地址 / 租户 / 用户 / 角色后点击“应用并刷新”；“重置为注入配置”可恢复注入值。运行时覆盖保存在浏览器 `localStorage`（键 `jn-harness-java.console.overrides`）。
   - 点击顶栏“初始化演示数据”，反馈条显示“演示数据已就绪：初始化完成”（再次点击为“已存在（幂等跳过）”），并列出工具、Agent、文档、会话、执行等计数。
   - 左侧导航可在“概览”与八大能力面板（Agent 执行、工具治理、LLM 网关、大模型配置、记忆与知识、会话调度、质量评测、可观测、协议适配）间切换。

CORS 与代理说明：

- 后端默认允许的前端来源为 `http://localhost:5173`、`http://127.0.0.1:5173`（配置项 `harness.console.allowed-origins`，环境变量 `HARNESS_CONSOLE_ALLOWED_ORIGINS`）。若前端换到其他端口（如 5174），需在启动后端前设置允许来源，例如：

```powershell
$env:HARNESS_CONSOLE_ALLOWED_ORIGINS = "http://localhost:5174,http://127.0.0.1:5174"
```

- 也可在 `.env.local` 中设置 `VITE_HARNESS_USE_PROXY=true`，由 Vite 把同源 `/api` 代理到 `VITE_HARNESS_PROXY_TARGET`（默认同 API 地址，即 `http://localhost:8080`），从而规避浏览器跨域限制。
- 环境变量在 `npm run dev` 启动时注入，修改 `.env.local` 后需重启开发服务器。
- 若后端设置了 `HARNESS_SERVICE_TOKEN`，前端需在 `.env.local` 配置相同的 `HARNESS_SERVICE_TOKEN` / `VITE_HARNESS_SERVICE_TOKEN`（构建期注入，不写入 localStorage、不回显；仅限本地演示，共享 / 生产环境应保持后端令牌为空或由反向代理注入）。

常用脚本（在 `JN-Harness-Java/frontend` 下执行）：

| 命令 | 说明 |
| --- | --- |
| `npm run dev` | 启动 Vite 开发服务器（默认 5173） |
| `npm run build` | 生产构建，产物输出到 `frontend/dist/` |
| `npm run preview` | 预览生产构建产物（默认 5173） |
| `npm run typecheck` | 运行 `vue-tsc --noEmit` 与 `tsc --noEmit` 类型检查 |
| `npm run test` | 运行 Vitest 单元测试（`tests/**/*.spec.ts`，jsdom 环境） |

常见问题（后端离线、401 `AUTH_FAILED`、CORS、端口占用、SSE 断流、跨租户 Trace、演示数据持久化、自定义模型测试失败、平台默认模式自动回退等）详见 [frontend/README.md](./frontend/README.md) 常见问题章节。

### 3.5 调用示例：提交一次 Agent 执行

`local` profile 下演示租户 `demo-tenant` 默认启用了六类内置垂直 Agent。执行接口必须携带 `X-Tenant-Id` 请求头：

```powershell
$headers = @{ "X-Tenant-Id" = "demo-tenant"; "X-User-Id" = "alice" }
$body = @{
  agentId = "report-gen"
  input   = "请生成本季度经营报告"
} | ConvertTo-Json
$result = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/agents/executions `
  -Headers $headers -ContentType "application/json; charset=utf-8" -Body $body
$result | ConvertTo-Json -Depth 6
```

```bash
curl -s -X POST http://localhost:8080/api/agents/executions \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: demo-tenant" \
  -H "X-User-Id: alice" \
  -d '{"agentId":"report-gen","input":"请生成本季度经营报告"}'
```

随后可查询执行详情与事件流（注意接口按租户隔离，跨租户或不存在统一返回 404）：

```bash
curl -s http://localhost:8080/api/agents/executions/{executionId} -H "X-Tenant-Id: demo-tenant"
curl -s http://localhost:8080/api/agents/executions/{executionId}/events -H "X-Tenant-Id: demo-tenant"
```

### 3.6 独立启动 LLM 网关（可选）

`harness-llm-gateway` 内置独立启动类 `LlmGatewayApplication`，默认端口 8081，提供 OpenAI 兼容接口：

```bash
cd JN-Harness-Java/backend
mvn -q -pl harness-llm-gateway -am spring-boot:run
# 或打包后按模块 classpath 启动 LlmGatewayApplication，例如在 IDE 中直接运行该类
```

```bash
curl -s -X POST http://localhost:8081/v1/chat/completions \
  -H "Content-Type: application/json" -H "Authorization: Bearer <虚拟Key>" \
  -d '{"model":"rag-chat","messages":[{"role":"user","content":"你好"}]}'
```

请求体支持 `stream`、`scene`、`temperature`、`max_tokens`，响应包含 `usage`、`x_harness`（逻辑/实际模型、后端、缓存命中、降级）与 `metering`（成本、节省 token）信息。

主应用（`harness-app`）同样装配并开放 `POST /v1/chat/completions`（`AgentRuntimeConfiguration` 装配 `LlmGatewayController`，`/v1/**` 开启 CORS）：可直接用控制台签发的虚拟 Key 调用当前平台模式下的逻辑模型，`stream=true` 时逐帧返回 `chat.completion.chunk` SSE，末帧带 `usage`/`x_harness`/`metering` 并以 `data: [DONE]` 结束。独立网关仅装配确定性桩后端，未知路径返回 404 `NOT_FOUND`、不支持的方法返回 405 `METHOD_NOT_ALLOWED`。

---

## 4. 快速功能测试

本节以“后端 `local` profile（8080）+ 前端控制台（5173）”为环境，按界面操作给出端到端功能验证步骤与预期结果。除特别说明的大模型真实 Provider 外，全部操作均在浏览器 `http://localhost:5173` 中完成，无需外部中间件与外网。

### 4.1 测试前准备

1. 终端 1 启动后端：`cd JN-Harness-Java` 后执行 `.\scripts\start-local.ps1`（已构建过可加 `-SkipBuild`），确认 `http://localhost:8080/actuator/health` 返回 `status=UP`。
2. 终端 2 启动前端：`cd JN-Harness-Java\frontend` 后执行 `npm install`、`npm run dev`，确认终端输出本地地址（默认 `http://localhost:5173`）。
3. 浏览器打开 `http://localhost:5173`，确认顶栏右侧连接状态徽标为“后端在线”，默认上下文为租户 `demo-tenant`、用户 `demo-user`、角色 `TENANT_USER`。
4. 测试数据说明：演示数据初始化标记、自定义大模型配置、平台默认调用模式分别持久化在本机 JSON 文件（`harness.console.demo-seed-file`、`harness.console.model-config-file`、`harness.console.llm-mode-file`，默认位于 `${java.io.tmpdir}/jn-harness-local/`）。如需干净环境，可停止后端后删除对应文件（或整个 `jn-harness-local` 目录）再重启，然后重新点击“初始化演示数据”。

### 4.2 初始化演示数据与概览页

1. 在任意页面点击顶栏“初始化演示数据”（也可在概览页点击同名按钮）。
2. 预期反馈条显示“演示数据已就绪：初始化完成”（再次点击为“已存在（幂等跳过）”），并列出工具、Agent、文档、会话、执行等计数。
3. 回到左侧导航“概览”（`/`），逐区检查：
   - “运行画像”：展示 profile、`演示数据已初始化` 标签、当前租户 / 用户 / 角色、服务令牌校验与能力域标签；
   - “八大能力域”：8 张入口卡片，点击“进入<域> →”可跳转对应面板；
   - “演示数据初始化”：展示 counts 与关键实体标识（工具 / Agent / 文档 / 会话 / 评测等），并提供面板快捷跳转；
   - “预置演示场景”：10 个场景卡片，每张带“触发场景”按钮与“前往xxx”链接；
   - “场景执行结果”：触发后展示最近一次场景的摘要、`errorCode`、命中环、`traceId` 与实体，可展开“查看场景详情 details”查看完整 JSON。

### 4.3 预置演示场景（10 个）

操作步骤（任选一个场景）：

1. 在概览页“预置演示场景”中找到目标场景卡片，点击“触发场景”。
2. 概览页下方“场景执行结果”会刷新为本次结果：展示 `scenarioId`、状态与摘要，关键实体以标签 / 键值形式呈现；点击“查看场景详情 details”可展开原始响应 JSON。
3. 结果中的“继续查看”等链接可跳转到对应能力面板继续观察（如治理、评测、协议等）。

| scenarioId | 场景 | 预期关键结果 |
| --- | --- | --- |
| `l3-block` | L3 高危工具拦截 | 对工具 `console_l3_wipe_tool` 判定为拒绝，`errorCode=TOOL_L3_FORBIDDEN`、`hitRing=2:registration` |
| `ring-short-circuit` | 八环短路：污点-汇点 | 携带 `tainted=true` 判定为 `FORBIDDEN`、`hitRing=7:taint-sink` |
| `credential-replay` | 一次性凭据重放与篡改 | 各步状态依次为 `CONSUMED` / `CREDENTIAL_REPLAYED` / `CREDENTIAL_MISMATCH` / `CONSUMED` |
| `approval-flow` | 人工审批流转 | 生成两个审批任务并分别批准 / 拒绝，返回 `approvalIds` 与状态流转 |
| `memory-cleanup` | 租户记忆清理 | 清理报告 `status=COMPLETED`，返回 `auditRecordId` 与清理计数 |
| `eval-regression` | 评测回归触发 | 返回 `changeId`、`taskIds`、`reportIds`、`blocksRelease` |
| `protocol-approval` | AG-UI 审批运行 | 返回 `executionId`、`agentId`、`taskId`，供协议面板订阅事件流并回传审批命令 |
| `sse-resume` | SSE 断点续传 | 返回 `executionId`、`eventCount`、`lastEventId`，供协议面板续传演示 |
| `report-generation` | 多轮报告生成 | 返回 `executionId`、`traceId` 与报告结论 |
| `a2a-chain` | A2A 链式协同 | 返回 `chainId`、`taskIds` 与链路状态 |

> 说明：场景接口为 `POST /api/console/demo/scenarios/{scenarioId}`，触发前会自动幂等初始化演示数据；未知 `scenarioId` 返回 404。

### 4.4 Agent 执行与 SSE 事件时间线（`/agents`）

1. 左侧导航进入“Agent 执行”。若“执行表单”的 Agent 下拉为空，先回到顶栏点击“初始化演示数据”。
2. 在“执行表单”中：
   - Agent 选择 `report-gen`（报告生成 Agent），下方摘要标签展示其默认模型、工具与技能域；
   - 点击任一预置输入按钮（如“多轮自主执行：季度经营报告”“L3 高危工具拦截”“退款审批（L2）”）或手动在“执行输入”中填写指令；
   - 可选：在输入区 `ModelPicker` 选择自定义模型（未选择时使用 Agent 默认模型）；按需填写“最大迭代”“Token 预算”“超时（ms）”（留空使用默认）。
3. 点击“提交执行”。预期：
   - 中列“事件时间线”：SSE 阶段标签变化并展示当前执行、已加载条数、最大 `seq`；SSE 元信息展示 `Last-Event-ID`、已接收帧、已追加（去重）、SSE 最大 `seq`、关闭原因；事件按序追加到时间线；
   - 右列“执行检查器”：展示状态、轮次 / Token、`terminationReason`、`conclusion`、`error`、轨迹步骤，并可通过“原始事件 JSON”下拉查看单条事件原文；
   - 下方“历史执行”：新增本次执行（状态、`executionId`、`agentId`·轮次·Token、结论 / 终止原因、时间、事件数），点击历史项可切换查看，点击“刷新执行详情”可重新拉取。
4. 断线续传验证：点击“断开 SSE”，在“续传起点 seq”填入已接收过的某个 `seq` 后点击“断点续传”，或点击“从头重放”。预期续传只追加缺失事件、不重复追加（可通过“已追加（去重）”与最大 `seq` 核对），时间线与检查器保持一致。
5. 可再用其余预置输入（如“L3 高危工具拦截”“退款审批（L2）”）分别提交，观察不同指令下的工具治理事件与结论差异。

### 4.5 工具治理与权限判定（`/governance`）

1. 进入“工具治理”，点击“刷新治理数据”。检查：
   - “治理概览”：策略版本与告警数、工具总数（可执行 / 仅计划输出）、累计判定、一次性凭据、人工审批（待处理 / 共 N 条）与八环列表；
   - “工具注册表”：工具名称、风险与动作、能力标记（含“仅计划输出（L3）”）、护栏与状态。
2. L3 拦截验证（判定模拟）：
   - 在“判定模拟”的“工具”下拉中选择带“仅计划输出（L3）”标记的工具（如 `console_l3_wipe_tool`，选项格式为“名称（toolId）· 风险等级 · 仅计划输出”；也可在“工具注册表”点击“选用”自动带入）；
   - “参数 params”可保持默认（如 `{"orderId":"ORD-2026-DEMO-001","amount":128}`）；
   - 点击“提交判定模拟”。预期“最近一次判定结果”中 `effect=FORBIDDEN`、`errorCode=TOOL_L3_FORBIDDEN`、命中环显示 `2:registration`，“八环判定流程”高亮第 2 环短路；可在“原始判定响应 JSON”查看完整响应。点击“重置上下文开关”可恢复上下文默认值。
3. 污点-汇点验证：选择带“数据汇点”标记的工具，勾选上下文“污点 tainted”，点击“提交判定模拟”。预期 `effect=FORBIDDEN`、命中环 `7:taint-sink`。
4. 一次性凭据签发与核销：
   - 在“一次性执行凭据签发”中选择工具，按需填写有效期（`ttlSeconds`）、参数 JSON（签发时写入摘要）、资源 `resourceUrn` 与执行 `executionId`，点击“签发一次性凭据”；
   - 预期展示明文 `token`（仅展示一次）、`credentialId`、`masked` 与过期时间；点击“填入核销表单”；
   - 在“凭据核销”中确认凭据 token、工具与参数均与签发时一致，点击“核销凭据”。预期显示“核销成功”及状态 `CONSUMED`；
   - 对同一 token 再次点击“核销凭据”：预期展示“凭据核销被拒绝”及 `errorCode=CREDENTIAL_REPLAYED`；
   - 重新签发一张凭据，将核销表单中的参数 JSON 改为不同内容后核销：预期 `errorCode=CREDENTIAL_MISMATCH`；改回原参数再次核销仍可成功（`CONSUMED`）。
5. 查看“判定历史”与“历史判定详情”（八环流程、命中规则、凭据 / 审批任务 ID、`traceId`、`executionId` 等）以及“策略版本信息”（策略包与角色-风险规则表）。
6. 也可回到概览触发 `l3-block`、`ring-short-circuit`、`credential-replay`、`approval-flow` 四个场景，在判定历史中对照结果。

### 4.6 LLM 网关（`/llm`）

1. 进入“LLM 网关”，查看“网关概览”（虚拟 Key 数、逻辑模型数、语义缓存命中率、今日调用 / Token、RPM / 月 Token 利用率）。
2. 签发虚拟 Key：在“虚拟 Key”区点击“签发虚拟 Key”，按弹窗完成签发；明文 Key 仅展示一次，请立即复制。列表中可查看 Key 并启停。
3. 路由解释：在“路由解释”选择逻辑模型（如 `report-gen`），场景可填对应场景（如 `report-gen` 或留空），点击“解释路由”。预期结果展示逻辑模型、场景、`sceneMatched`（场景命中 / 回退）、命中后端、回退后端、场景映射与原始 JSON。
4. 对话调试（语义缓存验证）：
   - “凭证来源”选择“虚拟 Key（通过 keyId 引用）”并选中已签发的 Key（或选择“明文 API Key”粘贴明文）；
   - “逻辑模型”选择 `rag-chat`（可按需填写场景、系统提示）；
   - “用户消息”输入内容（如“你好”），`temperature` 保持默认 0.7、`maxTokens` 保持默认 1024，点击“发送对话”；
   - 预期“对话结果”展示逻辑模型、`cacheHit`、`degraded`、`sceneMatched`、`finishReason`、回复 `content`、`x_harness` 路由与执行信息、`usage` 与完整响应 JSON；“最近发送”列表记录本次对话并可点击切换查看；
   - 再次发送**完全相同**的用户消息（同一逻辑模型、同一凭证）：预期第二次 `cacheHit=true`（缓存命中）、`savedTokens` 增长，“语义缓存统计”命中率上升，“配额仪表”“计量汇总与明细”同步更新；
   - 点击“清空历史”可清除最近发送列表。

### 4.7 大模型配置与平台默认调用模式（`/models`）

A. 本地桩自定义模型（离线验证）：

1. 进入“大模型配置”，点击右上角“新建配置”。
2. 在“新建大模型配置”弹窗中填写：名称 `e2e-local-stub`、Provider 选择“本地确定性桩”（`local-stub`，免 Key）、模型 `local-stub`（Base URL 默认 `stub://local`）、API Key 留空；勾选“启用该配置（启用即注册路由，可在输入区模型选择器中选择）”，点击“保存”。
3. 预期“我的模型”表新增该配置：API Key 显示“未设置”、状态“启用”、逻辑模型 ID 为 `custom:demo-tenant:<configId>`（可点击复制）。点击行内“测试连接”，预期显示“连接成功 · 耗时 …ms · 实际模型 local-stub · 后端 …”。
4. 模型选择器联动：进入“Agent 执行”或“LLM 网关 → 对话调试”，在输入区右下角打开 `ModelPicker`，按名称 / Provider 过滤或用键盘 ↑/↓/Enter 选择 `e2e-local-stub`：
   - `/agents` 提交一次执行，执行检查器与结果中 `logicalModel` 命中 `custom:demo-tenant:<configId>`；
   - `/llm` 发送对话，对话结果中逻辑模型为 `custom:demo-tenant:<configId>`（`x_harness` 中可见 `provider=LOCAL_STUB`、`backendId=console-user-<configId>`）；
   - 在 `ModelPicker` 选择“平台默认”可恢复 Agent 默认模型 / 内置逻辑模型；最近使用与选中值按租户保存在 `localStorage`，底部“管理大模型配置”可跳回 `/models`。
5. 停用 / 删除回退：在“我的模型”中停用（或删除并在“删除大模型配置”弹窗二次确认）刚才的配置。重新打开 `ModelPicker`，预期选择自动回退为“平台默认”并提示“所选模型已停用或删除，已切换为平台默认”。

B. 平台默认调用模式：

1. 在 `/models` 顶部“平台默认调用模式”区查看当前模式摘要（当前模式 / 远端模型 / 更新时间）。
2. 点击“平台默认远端模型”分段按钮：若当前租户没有已启用且非 `local-stub` 的配置，区域会提示“当前租户暂无已启用的非本地桩配置，请先创建并启用非本地桩配置。”并提供“新建配置”按钮；点击后创建一个真实 Provider 类配置（可选）：
   - Provider `deepseek` / `qwen` / `sglang-triton`：Base URL 可使用默认值，填写模型与 API Key；
   - Provider `openai-compatible`：必须填写 Base URL（指向任意 OpenAI 兼容服务，含本地 mock 上游），填写模型与 API Key；
   - 启用保存后回到“平台默认调用模式”，在下拉“平台默认远端模型配置”中选择该配置，点击“保存调用模式”，预期出现保存成功提示（失败时展示“保存平台默认调用模式失败”及错误信息）。
3. 验证生效：在 `/llm` 对话调试或 `/agents`（不显式选择自定义模型）发起调用，预期内置逻辑模型统一路由到固定后端 `platform-remote`；切换模式后旧的语义缓存被清空，新模式下再次相同请求可命中新缓存。
4. 验证持久化：保持 `openai-compatible` 后刷新页面 / 重启后端（保留 `harness.console.llm-mode-file`），模式与所选远端配置仍在。
5. 验证自动回退：在“平台默认远端模型”启用状态下，对当前选中的远端配置执行停用、删除或编辑改为 `local-stub`：预期后端自动回退 `stub`，刷新 `/models` 时展示回退提示（“知道了”可关闭），并可在“可观测 → 审计记录”看到 `LLM_MODE_FALLBACK` 审计（原因分别为 `CONFIG_DISABLED` / `CONFIG_DELETED` / `CONFIG_CHANGED_TO_LOCAL_STUB`）。
6. 审计核对：手动切换模式写 `LLM_MODE_CHANGED`；编辑当前平台远端配置并保存会即时重绑 `platform-remote`、清空语义缓存并写 `LLM_MODE_REBOUND`；上述响应与审计记录均不含明文 API Key。
7. 验证结束后，建议切回“本地确定性桩”并点击“保存调用模式”，恢复离线演示环境。

C. 可选真实 Provider：`deepseek` / `qwen` / `openai-compatible` / `sglang-triton` 需要正确的 Key 与网络，行内“测试连接”成功 / 失败均展示耗时与错误信息且不回显 API Key 明文；无真实 Key / 外网时可跳过，或使用本地 OpenAI 兼容 mock 上游替代。

### 4.8 记忆与知识（`/memory`）

1. 进入“记忆与知识”，查看“知识概览”：文档 `documentCount`、向量 `vectorCount`、分块 `chunkCount`、图谱节点 / 边、摄取任务与 L0–L3 记忆计数（初始化演示数据后应有 2 篇演示文档、图谱节点 / 边与 L0–L3 记忆）。
2. 分层记忆：
   - 在“分层记忆”区切换 L0–L3 层标签（带计数），观察不同层记忆内容（Checkpoint、日速记、原子记忆、画像等）；
   - 使用筛选（可选“会话 sessionId”“类型 type”，勾选“包含失活记录”）后点击“查询记忆”，“重置筛选”可清空条件；
   - 点击列表项查看“记忆详情”：内容 `content` 与元数据 `metadata`。
3. 记忆清理与审计：
   - 会话级：在“会话级清理”的 `sessionId` 填入目标会话（可点“使用筛选会话”），点击“清理会话记忆”；
   - 租户级（谨慎）：点击“清理租户记忆”，在二次确认后执行；
   - 预期“最近一次清理报告”展示 `reportId`、`status=COMPLETED`、范围 / 会话、`auditRecordId` 与各层计数；“清理报告 / 审计列表”新增记录，同时“知识概览”的 L0–L3 与 memory 计数刷新。也可在概览触发 `memory-cleanup` 场景一键验证。
   - 注意：租户级清理会清空演示记忆；若后续仍需 L0–L3 演示记忆，可删除 `console-demo-seeds.json` 并重启后端后重新点击“初始化演示数据”。
4. 知识图谱：
   - 在“知识图谱”表单中可填主题 `topic`（如“季度经营报告”或“华东区”）、节点上限 `limit`（1–50）、扩展深度 `depth`（1–5），点击“加载图谱”；
   - 图区域渲染 ECharts 图谱，元信息展示 tenant / topic / depth / limit / 节点 / 边 / 路径 / 置信度；点击任意节点，下方展示“节点详情”“节点属性 properties”与“关联路径”。点击“重置”可清空条件。
5. 统一检索：
   - 在“统一检索”输入与演示文档相关的问题（如“华东区回款风险”或“2026Q1 季度经营报告 收入 成本”；输入框占位示例为“例如：差旅报销的住宿标准是多少？”），保持 `topK`（1–50）、`minSimilarity`（0–1）默认或按需调整，点击“统一检索”；
   - 预期结果展示 tenant、密级、证据数与 vector / graph / metric 分组结果；点击“清空结果”可复位。

### 4.9 会话调度（`/sessions`）

1. 进入“会话调度”，点击“刷新会话”。
2. 创建演示会话：在“创建演示会话”表单中 `sessionId` 可留空自动生成（或填 `sess-demo-001`）、`agentId` 可选（默认 `report-gen`）、`userId` 可选（默认当前用户），点击“创建会话”。预期自动选中并加载详情；“会话列表”项展示 `sessionId`、状态、队列数、执行数、运行中执行、用户与最近活跃时间。
3. 查看状态机与时间线：在“当前状态机与时间线”区确认会话状态机（NOT_EXISTS → ACTIVE → COMPLETED / CLOSED / EXPIRED）与执行状态机（DISPATCHING → RUNNING / IDLE、RUNNING → IDLE、IDLE → DISPATCHING）高亮当前状态；查看“流转历史”与“恢复事件时间线”。
4. 提交命令：在“会话操作 → 提交命令”填写输入（如“生成季度经营报告”），`commandId` 可选、`agentId` 可选（默认 `report-gen`），点击“提交命令”。预期展示最近一次命令提交结果，且“队列、租约与关联执行”中的 `SessionCommandQueue` 队列条目、关联执行与命令记录更新；点击“刷新详情”或“刷新会话”观察状态机与流转历史变化。
5. 心跳与恢复：
   - 在“心跳与恢复”中留空 `executionId`（自动定位 RUNNING 执行）或点击“使用选中执行”，点击“发送心跳”；
   - 点击“模拟心跳丢失”：预期产生 `HEARTBEAT_LOST_FORCE_END` 恢复事件并出现在“恢复事件时间线”；
   - 点击“发起恢复”观察恢复流程事件。
6. 强制结束（二次确认）：
   - 在“执行 executionId”中填入 / 选择执行（若填入 IDLE 状态执行，会演示 `INVALID_STATE_TRANSITION` 状态机拦截）；
   - 选择“目标会话状态”（不指定默认 CLOSED，可选 CLOSED / COMPLETED / EXPIRED），可按需填写原因 `reason`；
   - 点击“强制结束”并在二次确认弹窗中确认。预期会话状态按目标状态流转并产生对应流转历史。

### 4.10 质量评测与自动回归（`/evaluation`）

1. 进入“质量评测”。初始化演示数据后，“评测数据集”中应已有“控制台演示 RAG 评测集”与“控制台演示 Agent 评测集”，“回归映射”中已有一条 `changeType=PROMPT`、层 `AGENT`、目标 `report-gen` 的映射，“RAG / Agent 评测任务”中有基线任务。
2. 新建数据集（可选）：在“评测数据集”表单填写名称（必填）、评测层（必填，RAG / AGENT）、目标 Agent（可选）、备注 / 描述与用例 JSON 数组（可选），点击创建；点击已有数据集的“填入表单”可复用字段。
3. 创建并执行评测任务：
   - 在“创建评测任务”选择评测层（必填）、数据集（必填），可选填数据集版本与 Agent（AGENT 层可选）；
   - 点击“创建并执行任务”：前端最多等待 5 秒，若任务仍为 RUNNING 会自动轮询；
   - 在“RAG / Agent 评测任务”列表点击该任务行选中，在“任务报告与门禁”点击“刷新报告”查看 `passed`（通过 / 未通过）、`blocksRelease`（阻断 / 不阻断）、`metrics` / `baselineMetrics` / `metricDeltas` 对比与 `caseResults` 用例结果；
   - 点击“重跑选中任务”可重新执行；在“基线查询”“历史趋势”查看基线与趋势折线图。
4. 注册回归映射（已有可跳过）：在“注册回归映射”填写变更类型 `changeType`（必填，如 `PROMPT`）、评测层（必填）、数据集（必填），可选填目标 Agent 与数据集版本，点击“注册映射”；“回归映射”表展示 `mappingId`、`changeType`、`layer`、`targetAgentId`、`datasetId`、`datasetVersion`、`enabled`。
5. 触发变更回归：在“触发变更回归”选择变更类型 `changeType`（必填），`changeId` 可留空自动生成 `console-change-*`，AGENT 层变更需填写 `agentId`（RAG 层可选），可填变更摘要 `summary`，点击“触发变更回归”。预期按回归映射自动生成任务与报告并计算 `isReleaseBlocked`。
6. 变更回归详情查询：
   - 在“变更回归详情查询”填入 `changeId`（也可先回概览触发 `eval-regression` 场景，从结果实体中复制 `changeId`），点击“查询变更”；
   - 预期显示 `isReleaseBlocked`（阻断发布 / 允许发布）、任务数、报告数，以及报告表（`reportId`、`taskId`、层、`passed`、`blocksRelease`、`regressed`、`baselineUpdated`）；点击“查看报告”查看门禁详情。
7. 可回到概览执行 `eval-regression` 场景做一键回归验证。

### 4.11 可观测（`/observability`）

1. 进入“可观测”，点击“刷新全部”。
2. Trace 列表与链路详情：设置 `limit`、`spanLimit` 后点击“加载”；表格展示 `traceId`、根 Span、状态、耗时、Span（错误）数、`executionId` / `agentId` 与开始时间。点击任意行，在“链路详情”查看 waterfall（按父子缩进、横条、状态、耗时、起止时间）；点击某个 Span 查看详情与 Span 属性 `attributes`；点击“关联日志与审计（N / N）”打开抽屉查看该 Trace 关联的结构化日志与审计记录。
3. 结构化日志：在“结构化日志”按 `traceId`、`level`、`component`、`limit`（1–500）筛选后点击“查询日志”；日志项展示 level、component、时间、message、`traceId` 与字段 details JSON；“重置”清空筛选。
4. 运行指标与趋势：在“运行指标”点击“刷新快照”查看指标卡片、短路分布 `shortCircuitByRing`、按 Agent 聚合表与按模型聚合表；在“指标趋势”点击快捷范围（最近 15 分钟 / 30 分钟 / 1 小时 / 6 小时 / 超限验证（1h / 30s 桶））或选择 from / to、`bucketMs` 后点击“查询指标”。预期正常范围渲染两张趋势图，“超限验证（1h / 30s 桶）”因桶数超过上限 60 返回 `VALIDATION_ERROR`。
5. 审计记录：点击“刷新审计”，按 `category`、`traceId`、`executionId` 等筛选，确认前面场景产生的审计（治理判定、清理报告、`LLM_MODE_*`、跨租户访问等）存在且字段已脱敏。
6. 告警：查看“告警”区的规则、活动告警、通知记录与手动评估入口，按需触发手动评估并刷新。

### 4.12 协议适配（`/protocol`）

1. 进入“协议适配”，点击“刷新全部”，查看“协议总览与 SSE 连接统计”指标卡片（含 `/api/protocol/sse/{executionId}` 统计）。
2. MCP 工具发现与调用：
   - 在“MCP 工具发现与调用”中，“请求模式”选择 `tools/list`，`X-Agent-Id` 可填（如 `console-agent`）或留空，点击“调用 tools/list”；预期右侧展示 JSON-RPC 响应（工具列表）；
   - 切换请求模式为 `tools/call`，填写工具名 `name`（如 `report.generate`）与 `arguments` JSON 对象，点击“调用 tools/call”查看结果或标准 JSON-RPC 错误；
   - 也可选择“原始 JSON-RPC”直接编辑请求体后点击“发送原始请求”；
   - 勾选“单帧 SSE（Accept: text/event-stream，解析 event/data 帧）”后再次提交，预期右侧切换为“单帧 SSE 响应”，展示 `event` / `id` / `seq`、JSON-RPC 错误码（如有）、`SSE 帧 data` 与原始响应文本。
3. A2A：
   - “A2A Agent 卡片”点击“发现 Agent”，点击任意卡片查看选中 Agent 卡片详情与 `capabilities`；
   - “A2A 任务列表”点击“刷新任务”，点击任务行查看触发 `input` 与 `result`；
   - “A2A 链式协同”填写链路输入 `input` 与预算 `budget`，点击“触发链式协同演示”，在链路列表查看链 ID / 状态 / 子任务数 / 创建时间；点击链路查看详情与子任务表（`depth`、`taskId`、来源→目标 Agent、状态、`budget`、失败信息、创建 / 完成时间），可点击“刷新链列表”“刷新链详情”。
4. AG-UI 运行与审批：
   - 在“AG-UI 运行清单与创建”点击“一键触发审批演示”（或填写 `agentId`（如 `console-approval-agent`）、可选 `sessionId` / `executionId` / `role` / `maxIterations` / `tokenBudget` / `timeoutMs` 与运行输入后点击“创建 AG-UI 运行”）；预期“最近创建与审批演示结果”展示结果、运行列表新增记录，创建成功后自动连接事件流；
   - 在“AG-UI 事件流与审批命令”确认“目标 executionId”为该运行（也可手动填写），可点击“重新加载历史事件”“从头连接事件流”“以 Last-Event-ID 续传”“断开事件流”，观察阶段 / 关闭原因 / Last-Event-ID / maxSeq / 已接收 / 已追加标签与事件时间线（历史事件数 / 流式事件数）；
   - 当运行进入待审批状态时，“等待处理的人工审批”区出现：填写审批人 `approver`（如 `agui-operator`）与原因 `reason`（可选），点击“确认审批”“拒绝审批”或“中断运行”。预期“最近一次命令结果”更新，运行列表状态与事件流同步变化。
5. 通用 SSE 断线续传演示：
   - 在“通用 SSE 断线续传演示”点击“运行 sse-resume 场景”，预期自动回填 `executionId` 并展示 `executionId` / `eventCount` / `lastEventId`；
   - 设置“自动断开条数”（如 2，0 表示不自动断开），点击“连接 SSE 流”：流接收若干事件后自动断开，观察流状态 / 关闭原因 / 端点 / 轮次 / Last-Event-ID / maxSeq / 已接收 / 已追加标签；
   - 点击“以 Last-Event-ID 续传”（或手动填写 `Last-Event-ID`，格式如 `executionId:3`），预期只追加未接收事件，展示“跳过重复”计数与 `seq` 连续性摘要，续传事件时间线无重复；“主动断开连接”可结束当前流。

### 4.13 租户切换、角色与离线兜底

1. 租户隔离：将顶栏“租户”改为 `other-tenant` 后切换 / 刷新各面板：预期数据按租户隔离（如 `/models` 列表为空、`/agents` 历史为空、`/memory` 无文档、`/observability` 无 Trace），切回 `demo-tenant` 恢复。
2. 角色切换：将顶栏“角色”切换为 `TENANT_ADMIN`、`PLATFORM_AUDITOR` 后在各面板点击刷新：预期可见能力 / 审计行为随角色变化；非 `PLATFORM_AUDITOR` 角色跨租户读取 Trace 返回 404 / `FORBIDDEN` 属预期行为，切换为 `PLATFORM_AUDITOR` 后放行并产生审计记录（可在“可观测 → 审计记录”核对）。
3. 设置抽屉：点击顶栏“设置”打开“控制台设置”，可修改 API 地址、租户标识、用户标识、角色，查看当前运行配置（服务令牌 / 代理模式 / 连接状态）；点击“应用并刷新”按新配置重载页面（上下文变更会重新挂载当前视图）；点击“重置为注入配置”恢复 `.env.local` / 默认注入值。
4. 离线兜底：
   - 停止后端进程（或在设置抽屉把 API 地址改为不可用端口并“应用并刷新”）；
   - 预期顶栏连接状态徽标显示“后端离线”，页面顶部出现“后端服务未连接”横幅（含启动指引、“重试连接”“打开设置”），各面板展示错误态与重试入口而不白屏；
   - 重新启动后端后点击“刷新连接”或横幅“重试连接”，徽标恢复“后端在线”，各面板可正常刷新。

### 4.14 自动化回归命令

快速功能测试完成后，可执行以下自动化命令回归（详见第 5 节）：

```powershell
# 后端单元 / 集成测试与五场景演示
cd JN-Harness-Java\backend; mvn verify
cd JN-Harness-Java; .\scripts\demo.ps1 -SkipBuild

# 前端类型检查、单测与生产构建
cd JN-Harness-Java\frontend; npm run typecheck; npm run test; npm run build
```

---

## 5. 测试与验证

### 5.1 后端测试

```bash
cd JN-Harness-Java/backend
mvn test          # 全模块单元测试
mvn verify        # 全量构建 + 单元测试 + SpringBoot 装配/集成测试
```

- 共 83 个测试类、379 个测试用例（15 个模块，`mvn verify`），覆盖各能力模块的契约与场景测试，以及 `harness-app` 的装配测试（`HarnessBootstrapTest`、`ProfileConfigTest`、`ObservabilityWiringTest`、`ProtocolWiringTest` 等）。
- 核心链路集成测试 `backend/harness-app/src/test/java/com/jn/harness/app/CoreChainIntegrationTest.java` 以 `local` profile 覆盖五个场景：
  1. 报告生成 Agent 多轮自主执行（事件、Trace span 树与审计链）
  2. L3 高危工具仅计划输出、从模型可见工具中裁剪并拒绝执行
  3. 污点-汇点组合越权拦截、一次性凭据重放与篡改参数拦截
  4. 记忆清理审计报告与租户隔离
  5. 变更发布触发异步 Agent 回归、门禁判定与基线更新
- `local` profile 测试使用 H2 内存库、内存/本地文件存储与确定性模型桩，不访问外部网络与中间件。

### 5.2 前端控制台测试与构建

```powershell
cd JN-Harness-Java\frontend
npm run test        # Vitest（jsdom，tests/**/*.spec.ts）
npm run typecheck   # vue-tsc + tsc 类型检查
npm run build       # 生产构建，产物输出到 frontend/dist/
```

- 共 13 个测试文件、121 个 Vitest 用例：`tests/http.spec.ts`（默认请求头、令牌头、错误 JSON 解析、超时与取消）、`tests/sse.spec.ts`（SSE 帧解析、多行 `data`、`Last-Event-ID` 重连、`seq` 去重、终态结束）、`tests/resource.spec.ts`（`useAsyncResource` 过期响应保护与加载 / 空 / 错 / 重试状态机）、`tests/context.store.spec.ts`（上下文默认值、租户 / 角色切换与场景状态）、`tests/api.spec.ts`、`tests/common.components.spec.ts`、`tests/overview.view.spec.ts`、`tests/modelConfigs.store.spec.ts`（租户切换重载、最近使用 `localStorage`、选中项失效回退、平台调用模式加载 / 保存与回退提示）、`tests/modelPicker.spec.ts`（搜索 / Provider 过滤 / 分组 / 勾选 / 键盘 / 选择事件 / 空态 / 管理入口）、`tests/modelConfigView.spec.ts`（平台默认调用模式设置区）、`tests/agent.store.spec.ts`（提交执行超时策略）、`tests/protocol.store.spec.ts`（AG-UI 结果卡片状态同步）、`tests/memoryKnowledge.store.spec.ts`（记忆清理后刷新知识概览）。
- 用例基于 `jsdom` 环境运行，不依赖真实后端与外部网络；`npm run typecheck` 与 `npm run build` 分别验证类型检查与生产构建可用。

---

## 6. 演示路径

### 6.1 一键演示脚本

Windows PowerShell：

```powershell
cd JN-Harness-Java
.\scripts\demo.ps1                 # 自动构建后以独立临时目录运行五个场景并退出
.\scripts\demo.ps1 -SkipBuild      # 已构建时跳过打包
```

Linux / macOS：

```bash
cd JN-Harness-Java
./scripts/demo.sh
```

脚本以 `--spring.profiles.active=local --harness.demo.run=true --server.port=0` 启动 `LocalDemoRunner`，使用随机临时存储目录隔离数据，运行完五个场景后以退出码 0 结束；任一校验失败即抛出异常并以非零码退出。预期输出包含以下五节：

| 场景 | 演示内容 | 校验要点 |
| --- | --- | --- |
| 场景 1 | 报告生成 Agent 多轮自主执行 | 3 轮迭代；`evidence_search` / `report_generate` 工具调用事件；完整 trace span 树；工具结果与结论审计记录 |
| 场景 2 | 治理判定 | L3 工具 `isPlanOnly` 且不可执行、Agent 可见工具不含 L3、下游未被调用；污点-汇点在第 7 环拒绝不签发凭据；一次性凭据正常核销、重复核销 `CREDENTIAL_REPLAYED`、篡改参数 `CREDENTIAL_MISMATCH` 且不消耗 `jti` |
| 场景 3 | 记忆清理 | 清理报告状态 `COMPLETED`、计数准确（1 条记忆 + 1 条会话缓存）、审计记录租户与发起人、对照租户不受影响 |
| 场景 4 | 技能跨域隔离 | 显式模式跨域技能被拦截 `CROSS_DOMAIN`、跨域 `read_skill` 对外表现为 `NOT_FOUND`、注入片段不含跨域技能、业务域模式注入知识检索域技能 |
| 场景 5 | 评测变更自动回归 | 发布提示词变更自动触发 1 个回归任务并异步完成；报告通过、不阻断发布、更新基线；历史趋势包含 `CONCLUSION_QUALITY` 指标 |

结束时输出：

```
演示完成：5 个场景全部通过（事件流 / 治理判定 / 记忆清理 / 技能跨域隔离 / 评测回归）
```

### 6.2 手动演示路径

先按 3.2 或 3.3 启动后端服务（如需界面演示，请按 3.4 同时启动前端控制台），再按需调用：

1. **同步执行与事件查询**：`POST /api/agents/executions` → 记录返回的 `executionId` → 调用 `GET /api/agents/executions/{executionId}` 查看轨迹、token 与结论。
2. **SSE 流式订阅**：`GET /api/protocol/sse/{executionId}`（带上 `X-Tenant-Id`；断线重连可带 `Last-Event-ID` 或 `?lastEventId=` 续传）。
3. **AG-UI 异步运行**：`POST /api/protocol/agui/runs` 启动 → `GET /api/protocol/agui/runs/{executionId}/events/stream` 订阅 → 需要审批时用 `POST /api/protocol/agui/runs/{executionId}/commands` 回传确认/拒绝/中断。
4. **MCP 工具发现与调用**：向 `POST /api/protocol/mcp` 发送 JSON-RPC 请求（`tools/list`、`tools/call`），治理拒绝时返回标准 JSON-RPC 错误；`Accept: text/event-stream` 时以单帧 SSE 返回。
5. **A2A 协同**：`GET /api/protocol/a2a/agents` 发现 Agent Card → `POST /api/protocol/a2a/tasks` 发送任务 → `GET /api/protocol/a2a/tasks/{taskId}` 查询；或 `POST /api/protocol/a2a/chains` 触发“解析—测评—一致性—评分”链式协同。
6. **知识检索与评测**：可通过演示脚本场景 1（知识入库 + 证据检索）与场景 5（评测回归）观察完整闭环；评测与记忆清理等能力同时提供可编排的服务接口供后续扩展。

---

## 7. 配置说明

### 7.1 Profile 切换

- 默认 profile 为 `local`（见 `backend/harness-app/src/main/resources/application.yml`）。
- 切到 `prod`：

```bash
cd JN-Harness-Java/backend
java -jar harness-app/target/harness-app-1.0.0-SNAPSHOT.jar --spring.profiles.active=prod
```

### 7.2 关键配置项（`local`）

`application-local.yml`：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `spring.datasource.url` | `jdbc:h2:mem:harness;MODE=MySQL...` | H2 内存库（MySQL 兼容模式） |
| `spring.sql.init.schema-locations` | `classpath:db/migration/V1__init.sql` | 启动时初始化基础表结构 |
| `harness.storage.local-dir` | `${java.io.tmpdir}/jn-harness-local` | 本地文件存储根目录（知识原文、报告等） |
| `harness.storage.queue-dir` | `${java.io.tmpdir}/jn-harness-local/queues` | 评测异步任务本地队列目录 |
| `harness.sandbox.mode` | `local` | 本地受限子进程沙箱 |
| `harness.llm.mode` | `stub` | 无持久化平台调用模式设置时的首次启动默认（运行期由前端 `/models` 设置平台默认调用模式） |
| `harness.llm.semantic-cache-threshold` | `0.90` | 语义缓存命中阈值 |
| `harness.llm.agent.max-tokens` / `harness.llm.agent.temperature` | `4096` / `0.7` | Agent 模型调用默认输出预算与温度（`finishReason=length` 时自动翻倍重试一次，上限 16384） |
| `harness.evaluation.async` | `true` | 评测任务异步执行开关 |
| `harness.evaluation.gate.update-baseline-on-pass` | `true` | 评测通过是否更新基线 |
| `harness.protocol.mcp-timeout-ms` / `a2a-timeout-ms` / `agui-timeout-ms` | `5000` / `240000` / `5000` | 协议适配调用超时（A2A 默认 240s 以容纳真实模型多轮耗时） |
| `harness.protocol.approval-wait-timeout-ms` | `30000` | 人工审批等待超时 |
| `harness.demo.run` | 未设置（`demo.ps1/.sh` 设为 `true`） | 启用 `LocalDemoRunner` 演示并自动退出 |

控制台自定义大模型与平台默认调用模式相关配置项（`application.yml`，`local` / `prod` 通用）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `harness.console.model-config-file` | `${java.io.tmpdir}/jn-harness-local/console-model-configs.json`（`HARNESS_CONSOLE_MODEL_CONFIG_FILE` 覆盖） | 前端 `/models` 自定义大模型配置（含明文 API Key）的本机 JSON 持久化文件；接口、日志与审计仅出现掩码；仅用于本地演示，勿在共享环境写入真实密钥 |
| `harness.console.llm-mode-file` | `${java.io.tmpdir}/jn-harness-local/console-llm-mode.json`（`HARNESS_CONSOLE_LLM_MODE_FILE` 覆盖） | 平台默认调用模式（`stub` / `openai-compatible`）持久化文件；`harness.llm.mode` 仅在无此文件时作为首次启动默认 |
| `harness.console.demo-seed-file` | `${java.io.tmpdir}/jn-harness-local/console-demo-seeds.json` | 演示数据初始化标记持久化文件；重启后恢复 `demoSeeded` 并自动重建演示 Agent/工具注册，快照不含明文 Key |
| `harness.console.allowed-origins` | `http://localhost:5173,http://127.0.0.1:5173`（`HARNESS_CONSOLE_ALLOWED_ORIGINS` 覆盖） | 控制台 Web CORS 允许来源（逗号分隔）；前端端口变化或使用自定义地址时需同步调整 |

### 7.3 `prod` profile 与真实中间件接入

`application-prod.yml` 已给出外部中间件与大模型连接配置（通过环境变量覆盖），主要变量如下：

| 类别 | 环境变量 | 说明 |
| --- | --- | --- |
| 数据库 | `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_USER` / `MYSQL_PASSWORD` | MySQL 8，`spring.sql.init.mode=never`，迁移脚本见 `db/migration/V1__init.sql` |
| 缓存/消息 | `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD`，`RABBITMQ_HOST` / `RABBITMQ_PORT` / `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | Redis、RabbitMQ 连接信息 |
| 本地存储 | `HARNESS_STORAGE_DIR`、`HARNESS_QUEUE_DIR` | 对象/文件存储与队列目录 |
| 向量库 | `MILVUS_ENDPOINT`、`MILVUS_COLLECTION` | Milvus 向量检索 |
| 图数据库 | `NEO4J_URI`、`NEO4J_USER`、`NEO4J_PASSWORD` | Neo4j 图谱 |
| 指标库 | `CLICKHOUSE_URL`、`CLICKHOUSE_DB` | ClickHouse 指标 |
| 对象存储 | `MINIO_ENDPOINT`、`MINIO_BUCKET`、`MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY` | MinIO |
| 注册配置 | `NACOS_ADDR`、`NACOS_NAMESPACE` | Nacos（可选） |
| 沙箱 | `SANDBOX_IMAGE` | Docker 沙箱镜像，`harness.sandbox.mode=docker`、`network=none` |
| 上游模型 | `DEEPSEEK_BASE_URL` / `DEEPSEEK_API_KEY` / `DEEPSEEK_MODEL`、`QWEN_BASE_URL` / `QWEN_API_KEY` / `QWEN_MODEL`、`SGLANG_BASE_URL` / `SGLANG_MODEL`、`TRITON_ENDPOINT` | OpenAI 兼容接口与自托 SGLang+Triton |

真实中间件接入方式：所有外部依赖在代码中均通过端口接口抽象（如 `AtomicStore` / `CachePort` / `KeyValueStore` / `ObjectStorePort` / `QueueStore`、`DocumentStorePort` / `VectorStorePort` / `GraphStorePort` / `MetricStorePort` / `TextEmbedder`、`ModelClient`、`SandboxPort`），`harness-infrastructure` 提供 `local` 内存/本地文件适配；接入真实中间件时实现对应端口并在 `backend/harness-app/src/main/java/com/jn/harness/app/config/*Configuration` 中按 Profile 注册 Bean 即可，业务代码无需改动。其中沙箱已内置 `DockerSandboxAdapter`，将 `harness.sandbox.mode` 设为 `docker` 即生效；大模型侧已内置 `OpenAiCompatibleModelClient`，可直接在前端控制台 `/models` 配置 DeepSeek / Qwen / SGLang / 任意 OpenAI 兼容 Provider 的自定义模型（启用后以 `custom:<tenantId>:<configId>` 动态注册），并在 `/models` 顶部切换平台默认调用模式（`stub` / `openai-compatible`，后者将内置逻辑模型统一切到固定后端 `platform-remote`）；也可实现自定义 `ModelClient` 并替换 `resilientModelInvoker` 中的客户端。

### 7.4 前端控制台环境变量（`frontend/.env.local`）

复制 `frontend/.env.example` 为 `frontend/.env.local` 后按需修改（`.env.local` 已在 `.gitignore` 中忽略）。优先级：`VITE_HARNESS_*` > `HARNESS_*` > 内置默认值（服务令牌以 `HARNESS_SERVICE_TOKEN` 优先）。环境变量在 `npm run dev` / `npm run build` 时经 `vite.config.ts` 的 `loadEnv` 注入到 `__HARNESS_ENV__`，修改后需重启开发服务器或重新构建。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `VITE_HARNESS_API_BASE_URL` / `HARNESS_API_BASE_URL` | `http://localhost:8080` | 后端 API 基础地址 |
| `VITE_HARNESS_TENANT_ID` / `HARNESS_TENANT_ID` | `demo-tenant` | 默认租户（请求头 `X-Tenant-Id`） |
| `VITE_HARNESS_USER_ID` / `HARNESS_USER_ID` | `demo-user` | 默认用户（请求头 `X-User-Id`） |
| `VITE_HARNESS_ROLE` / `HARNESS_ROLE` | `TENANT_USER` | 默认角色（请求头 `X-Role`，可选 `TENANT_USER` / `TENANT_ADMIN` / `PLATFORM_AUDITOR`） |
| `HARNESS_SERVICE_TOKEN` / `VITE_HARNESS_SERVICE_TOKEN` | 空 | 与后端 `HARNESS_SERVICE_TOKEN` 一致；非空时自动附加 `X-Service-Token` |
| `VITE_HARNESS_USE_PROXY` | `false` | 为 `true` 时前端以同源 `/api` 请求，由 Vite 代理到后端，规避 CORS（仅开发服务器生效） |
| `VITE_HARNESS_PROXY_TARGET` | 同 `apiBaseUrl` | 开发代理目标地址（仅 `VITE_HARNESS_USE_PROXY=true` 时生效） |

说明：

- 切换租户 / 用户 / 角色或 API 地址也可在界面“设置”中修改，属于运行时覆盖，保存在浏览器 `localStorage` 的 `jn-harness-java.console.overrides` 键中；服务令牌仅来自构建期注入，不支持运行时覆盖，也不写入 `localStorage`、不在界面回显明文。
- 令牌进入前端产物的边界：`vite.config.ts` 会把服务令牌注入构建产物，任何能获取前端脚本的人都能读取该值；仅限本地演示使用，共享或生产环境应让后端 `HARNESS_SERVICE_TOKEN` 保持为空并隔离访问，或由反向代理统一注入 `X-Service-Token` 请求头。
- 后端 CORS 默认允许来源为 `http://localhost:5173,http://127.0.0.1:5173`（`harness.console.allowed-origins` / `HARNESS_CONSOLE_ALLOWED_ORIGINS`）；前端端口变化或使用自定义 `apiBaseUrl` 时需同步调整，或启用 `VITE_HARNESS_USE_PROXY=true`。
- 大模型配置的 API Key 由后端保存在本机 JSON 文件（`harness.console.model-config-file`），前端只接收掩码值，不写入 `localStorage`、URL 与日志。

---

## 8. 接口清单

### 8.1 通用约定

- 请求头：`X-Tenant-Id`（必填，缺失返回校验错误）、`X-User-Id`（可选，默认 `anonymous`）、`X-Trace-Id`（可选，缺省自动生成并写入响应头）。
- 协议扩展头：`X-Agent-Id`、`X-Role`、`X-Execution-Id`（MCP 等入口覆盖上下文）。
- 租户隔离：所有执行、任务、事件、链路查询强制按租户隔离，跨租户或记录不存在统一返回 404。
- 错误响应：统一错误码 `ErrorCode`（如 `TOOL_L3_FORBIDDEN`、`FORBIDDEN`、`CREDENTIAL_REPLAYED`、`CREDENTIAL_MISMATCH`、`VALIDATION_ERROR`、`NOT_FOUND`）。

### 8.2 HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/agents/executions` | 提交 Agent 执行（`agentId`、`input`、可选 `sessionId` / `executionId` / `maxIterations` / `tokenBudget` / `timeoutMs` / `role` / `logicalModel`），返回状态、结论、token、轨迹与事件；`logicalModel` 可显式覆盖 Agent 默认逻辑模型（含 `custom:<tenantId>:<configId>`） |
| GET | `/api/agents/executions/{executionId}` | 查询执行详情（轨迹、事件、终止原因） |
| GET | `/api/agents/executions/{executionId}/events` | 查询执行结构化事件列表 |
| GET | `/api/protocol/sse/{executionId}` | 订阅执行 SSE 事件流，支持 `Last-Event-ID` 头或 `lastEventId` 参数续传，终态事件后自动结束 |
| POST | `/api/protocol/mcp` | MCP Server JSON-RPC（工具发现 `tools/list`、工具调用 `tools/call`），`Accept: text/event-stream` 时单帧 SSE 返回 |
| GET | `/api/protocol/a2a/agents` | A2A Agent 发现 |
| GET | `/api/protocol/a2a/agents/{agentId}/card` | 获取指定 Agent 的 Agent Card |
| POST | `/api/protocol/a2a/tasks` | 发送 A2A 任务（经 `decay` 收窄权限与预算并传播链路标识） |
| GET | `/api/protocol/a2a/tasks/{taskId}` | 查询 A2A 任务状态与结果 |
| POST | `/api/protocol/a2a/chains` | 触发“解析—测评—一致性—评分”链式协同 |
| GET | `/api/protocol/a2a/chains/{chainId}` | 查询链路下全部任务 |
| POST | `/api/protocol/agui/runs` | 工作台发起 AG-UI 异步运行 |
| GET | `/api/protocol/agui/runs/{executionId}/events` | 查询 AG-UI 事件历史与待审批状态 |
| GET | `/api/protocol/agui/runs/{executionId}/events/stream` | AG-UI SSE 事件流（支持 `Last-Event-ID` 续传） |
| POST | `/api/protocol/agui/runs/{executionId}/commands` | 回传审核确认、拒绝或中断命令 |
| POST | `/v1/chat/completions` | OpenAI 兼容接口（主应用与独立 LLM 网关均暴露），支持 `stream`（SSE 逐帧 `chat.completion.chunk`）与 `scene`，响应含 `usage` / `x_harness` / `metering`（含 tools 与 `tool_calls` 协议字段） |
| GET | `/api/console/llm/model-configs` | 当前租户自定义大模型配置列表（掩码 API Key，不含明文） |
| POST | `/api/console/llm/model-configs` | 新建自定义大模型配置（Provider 预设、`local-stub` 免 Key；文件持久化到 `harness.console.model-config-file`） |
| PUT | `/api/console/llm/model-configs/{configId}` | 更新配置（`apiKey` 留空保留原 Key；更新当前平台远端配置时即时重绑 `platform-remote`、清空语义缓存并写 `LLM_MODE_REBOUND` 审计） |
| DELETE | `/api/console/llm/model-configs/{configId}` | 删除配置并注销对应路由 |
| POST | `/api/console/llm/model-configs/{configId}/enable` | 启用配置并注册自定义逻辑模型 `custom:<tenantId>:<configId>` |
| POST | `/api/console/llm/model-configs/{configId}/disable` | 停用配置并注销路由 |
| POST | `/api/console/llm/model-configs/{configId}/test` | 测试连接（不回显 API Key 明文） |
| GET | `/api/console/llm/mode` | 查询平台默认调用模式（`stub` / `openai-compatible`） |
| PUT | `/api/console/llm/mode` | 设置平台默认调用模式（全局生效，仅影响平台默认调用；`openai-compatible` 使用固定后端 `platform-remote`） |
| GET | `/actuator/health`、`/actuator/info`、`/actuator/metrics` | Spring Boot Actuator 健康检查与指标端点 |

### 8.3 内置垂直 Agent（`demo-tenant` 默认启用）

| Agent ID | 名称 | 默认逻辑模型 | 典型能力 |
| --- | --- | --- | --- |
| `report-gen` | 报告生成 Agent | `report-gen`（72B，章节摘要 7B） | 多源证据检索、指标查询、分章节报告生成 |
| `rag-chat` | RAG 问答 Agent | `rag-chat`（政策 FAQ 走 7B） | 知识检索问答、图谱/指标查询、引用来源 |
| `customer-followup` | 客户跟进 Agent | `customer-followup` | 客户画像、跟进策略与话术、记忆写入 |
| `stress-orchestration` | 压测编排 Agent | `stress-orchestration`（72B） | 压测方案、沙箱执行、报告汇总 |
| `defect-triage` | 缺陷归因 Agent | `defect-triage`（72B） | 日志/代码检索、证据链归因与置信度 |
| `case-heal` | 用例自愈 Agent | `case-heal` | 失败用例分析、修复与沙箱回归验证 |

---

## 9. 文档与目录

```
JN-Harness-Java/
├── backend/                    # 后端 Maven 工程（父工程与 14 个模块）
│   ├── pom.xml                 # 父工程（JDK 21 / Spring Boot 3.5.3 / Spring Cloud Alibaba 2023.0.3.3）
│   ├── harness-common/ ... harness-app/   # 14 个 Maven 模块
│   └── harness-app/src/main/resources/
│       ├── application.yml / application-local.yml / application-prod.yml
│       └── db/migration/V1__init.sql
├── frontend/                   # 前端控制台（Vue 3 + TypeScript + Vite 独立 npm 工程，不纳入 Maven）
│   ├── src/
│   │   ├── api/                # http.ts / sse.ts / console.ts / protocol.ts / types.ts
│   │   ├── stores/             # Pinia 状态（上下文、模型配置与各面板 store）
│   │   ├── views/              # 概览视图、八大能力面板与 ModelConfigView（/models）
│   │   ├── layouts/AppShell.vue# 侧栏导航、顶栏上下文、连接状态、设置抽屉与初始化演示数据
│   │   ├── components/         # 公共组件（StatePanel、JsonViewer、KeyValueList、StatusTag、EChart、EventTimeline、RingFlow）与 ModelPicker.vue
│   │   ├── composables/、config/、router/、styles/
│   │   └── main.ts、App.vue
│   ├── tests/                  # Vitest 用例（13 个 spec，121 个用例）
│   ├── .env.example            # 前端环境变量模板
│   └── README.md               # 前端控制台详细说明（含常见问题）
├── scripts/
│   ├── start-local.ps1 / .sh   # 一键构建并启动 local profile
│   └── demo.ps1 / .sh          # 一键运行五场景演示
├── README.md                   # 本文档
├── Core.md                     # 核心架构（Mermaid 架构图 / 八环流程图 / 时序图 / 记忆闭环 / 双状态机与说明）
├── Analysis.md                 # 模块分析文档
└── interview.md                # 面试问答文档
```

- 核心架构图示与逐图说明：[Core.md](./Core.md)
- 前端控制台（含 `/models` 大模型配置与平台默认调用模式）：[frontend/README.md](./frontend/README.md)（快速启动见 3.4 节，快速功能测试见第 4 节）
- 需求与规格：`../doc/项目需求-Java.md`、`../doc/项目需求-Java前端.md`、`../openspec/changes/build-agent-harness-java/`、`../openspec/changes/build-harness-java-frontend/`

---

## 10. 交付验证记录

验证环境：Windows 11 + JDK 21.0.6 + Apache Maven 3.8.8 + Spring Boot 3.5.3（`JAVA_HOME=C:\Java\jdk21`）。

| 验证项 | 执行命令 | 结果 |
| --- | --- | --- |
| 全量构建与测试 | 在 `JN-Harness-Java/backend` 下 `mvn -q verify` | 通过（退出码 0），14 个模块 65 个测试类全部通过，含 `CoreChainIntegrationTest` 五场景与 `LlmGatewayApplicationTest` |
| 五场景一键演示 | `powershell -ExecutionPolicy Bypass -File .\scripts\demo.ps1 -SkipBuild` | 通过（退出码 0），本地进程退出码 0；场景 1~5 自校验全部通过并输出“演示完成：5 个场景全部通过” |
| local profile 启动 | `powershell -ExecutionPolicy Bypass -File .\scripts\start-local.ps1 -SkipBuild -Port 18080` | 启动成功，Spring Boot 日志显示 `Started HarnessApplication`、Tomcat 监听端口正常 |
| 健康检查 | `GET /actuator/health` | `status=UP` |
| Agent 执行接口 | `POST /api/agents/executions`（`X-Tenant-Id: demo-tenant`，`agentId=report-gen`） | 返回 `status=COMPLETED`，含 `executionId`、`traceId` 与 5 条结构化事件 |
| 执行详情与事件查询 | `GET /api/agents/executions/{id}`、`GET /api/agents/executions/{id}/events` | 查询成功，轨迹、结论与事件列表返回正常 |
| 租户隔离抽查 | 使用 `X-Tenant-Id: other-tenant` 查询同一执行 | 返回 HTTP 404，跨租户不可见 |
| 大模型配置创建与测试连接（27.2-1） | `/models` 创建 `local-stub` 配置 `e2e-local-stub`（免 Key，逻辑模型 `custom:demo-tenant:fe151344-a485-4685-9965-8b9c8dbcdccc`）并「测试连接」 | 创建成功，测试连接「连接成功 · 耗时 0ms · 实际模型 local-stub」 |
| 输入区模型选择与执行/对话（27.2-2） | `/agents`（`report-gen`）与 `/llm` 对话调试输入区右下角 `ModelPicker` 选择 `e2e-local-stub` 后提交执行/对话 | 执行 `exec-2fc511ea-...` 完成；对话 `logicalModel=actualModel` 命中 `custom:demo-tenant:fe151344-...`（`provider=LOCAL_STUB`、`backendId=console-user-fe151344-...`） |
| 远端 Provider 兼容链路（27.2-3） | 配置 `openai-compatible` 配置 `e2e-mock-provider` 指向本地 OpenAI 兼容 mock 上游，测试连接并 `/llm/chat` 调用 | 测试连接 `ok:true`（48ms，`actualModel=mock-model`），对话命中 `custom:demo-tenant:4be12c62-...` 返回 `mock-upstream reply`；真实 DeepSeek 因未提供 Key/外网记为可选验证 |
| 停用/删除回退与错误（27.2-4） | 停用/删除临时配置 `e2e-temp-delete` 后观察选择器；直接以 `custom:demo-tenant:8728d2a2-...` 调用 `/llm/chat` 与 `/agents/executions` | 选择器回退「平台默认」并提示「所选模型已停用或删除，已切换为平台默认」；直接调用返回 HTTP 404 `NOT_FOUND`（未知的逻辑模型 / 大模型配置不存在） |
| 租户隔离与跨租户拒绝（27.2-5） | `X-Tenant-Id: other-tenant` 查询配置列表；以 other-tenant 虚拟 Key 调用 demo-tenant 的逻辑模型 | 配置列表 `items=[]`；跨租户调用 HTTP 403 `FORBIDDEN`（虚拟 Key 无权访问其他租户的自定义逻辑模型） |
| 重启后端持久化与密钥掩码（27.2-6） | 重启 `harness-app` 后查询 `GET /api/console/llm/model-configs` | 配置与启用状态保留，仅返回 `maskedApiKey`（如 `sk-e…5678`），响应无明文 API Key |
| 平台默认调用模式切换与自动回退（27.2-7） | `/models` 顶部切换 `openai-compatible` 选 `e2e-mock-provider`，验证内置逻辑模型/未指定模型 Agent 命中 `platform-remote` 与缓存清空；切回 `stub`；停用/删除/改为 `local-stub` 当前远端配置 | 命中 `platform-remote`（`actualModel=mock-model`），切换后旧语义缓存未命中、再次请求命中新缓存；切回 `stub` 恢复内置桩路由；三条路径均自动回退 `stub` 并产生 `LLM_MODE_FALLBACK` 审计（`CONFIG_DISABLED`/`CONFIG_DELETED`/`CONFIG_CHANGED_TO_LOCAL_STUB`） |
| 重启后模式保留与审计脱敏（27.2-8） | 切至 `openai-compatible` 选 `e2e-mock-provider` 后重启后端，查询 `GET /api/console/llm/mode` 与 `GET /api/console/observability/audit` | 模式与所选远端配置保留；审计记录与响应中均不含明文 API Key |

大模型配置端到端验收环境：`harness-app` 以 `--spring.profiles.active=local --server.port=8080` 启动（`HARNESS_CONSOLE_MODEL_CONFIG_FILE`/`HARNESS_CONSOLE_LLM_MODE_FILE` 指向临时目录，允许来源含 `http://localhost:5174`），前端 `npm run dev -- --port 5174`；远端 Provider 全链路以本地 OpenAI 兼容 mock 上游替代，真实 DeepSeek 因未提供 Key/外网记为可选验证。

结论：最终验证无失败项，各能力关键场景（执行事件流、治理判定、记忆清理、技能跨域隔离、评测自动回归、租户隔离、大模型配置与平台默认调用模式）均已验证通过。

