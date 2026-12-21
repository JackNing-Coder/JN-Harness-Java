# JN-Harness-Java 前端控制台

基于 Vue 3 + TypeScript + Vite + Pinia + Vue Router + ECharts 的本地控制台工作台，对接 `harness-app` 的 `/api/console/**` 管理端点与既有协议端点（MCP / A2A / AG-UI / SSE），用于本地演示 Agent 运行时、工具治理、LLM 网关、记忆与知识、会话编排、质量评测、可观测与协议适配八大能力域。另提供用户自定义大模型配置管理（`/models`）、平台默认调用模式设置与对话输入区模型选择器（`ModelPicker`）。

## 1. 环境要求

- Node.js >= 20（见 `package.json` 的 `engines` 字段）
- npm（随 Node.js 安装，仓库内提供 `package-lock.json`，建议使用 `npm install` 或 `npm ci`）
- 联调后端 `harness-app`：JDK 21 + Maven（默认端口 8080，`local` profile）

## 2. 快速开始

```powershell
cd JN-Harness-Java/frontend
npm install
npm run dev
```

启动后访问 <http://localhost:5173>。开发服务器默认端口 5173（被占用时会自动换用其他端口，`strictPort: false`）。

| 脚本 | 说明 |
| --- | --- |
| `npm run dev` | 启动 Vite 开发服务器（默认 5173） |
| `npm run build` | 生产构建，产物输出到 `dist/` |
| `npm run preview` | 预览 `dist/` 构建产物（默认 5173） |
| `npm run typecheck` | `vue-tsc` + `tsc` 类型检查 |
| `npm run test` | 运行 Vitest（jsdom）用例 |

## 3. 环境变量

复制 `.env.example` 为 `.env.local` 后按需修改（`.env.local` 已在 `.gitignore` 中忽略）。优先级：`VITE_HARNESS_*` > `HARNESS_*` > 内置默认值。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `VITE_HARNESS_API_BASE_URL` / `HARNESS_API_BASE_URL` | `http://localhost:8080` | 后端 API 基础地址 |
| `VITE_HARNESS_TENANT_ID` / `HARNESS_TENANT_ID` | `demo-tenant` | 默认租户（请求头 `X-Tenant-Id`） |
| `VITE_HARNESS_USER_ID` / `HARNESS_USER_ID` | `demo-user` | 默认用户（请求头 `X-User-Id`） |
| `VITE_HARNESS_ROLE` / `HARNESS_ROLE` | `TENANT_USER` | 默认角色（请求头 `X-Role`，跨租户可观测演示可设为 `PLATFORM_AUDITOR`） |
| `HARNESS_SERVICE_TOKEN` / `VITE_HARNESS_SERVICE_TOKEN` | 空 | 与后端服务令牌一致；非空时自动附加 `X-Service-Token` |
| `VITE_HARNESS_USE_PROXY` | `false` | 为 `true` 时前端以同源 `/api` 请求，由 Vite 代理到后端，规避 CORS |
| `VITE_HARNESS_PROXY_TARGET` | 同 `apiBaseUrl` | 开发代理目标地址（仅 `VITE_HARNESS_USE_PROXY=true` 时生效） |

说明：

- 切换租户/用户/角色或 API 地址也可在界面“设置”中修改，属于运行时覆盖，保存在 localStorage 的 `jn-harness-java.console.overrides` 键中。
- 服务令牌只来自构建期注入，不支持运行时覆盖，也不写入 localStorage、不在界面回显明文。
- **令牌进入前端产物的边界**：`vite.config.ts` 通过 `loadEnv` 读取 `HARNESS_SERVICE_TOKEN` 并以 `define.__HARNESS_ENV__` 注入到构建产物中，任何能获取前端脚本的人都能读取该值。因此仅限本地演示使用；共享或生产环境应让后端 `HARNESS_SERVICE_TOKEN` 保持为空并隔离访问，或由反向代理统一注入 `X-Service-Token` 请求头。

## 4. 与 local 后端联调

1. 启动后端（默认 8080，`local` profile）：

   ```powershell
   # 在 JN-Harness-Java 目录下；Windows 脚本会先 mvn -q -DskipTests package 再启动 jar
   ./scripts/start-local.ps1
   # 已构建过可跳过编译
   ./scripts/start-local.ps1 -SkipBuild
   ```

   ```bash
   # Linux / macOS
   ./scripts/start-local.sh
   ```

   或直接在 `JN-Harness-Java/backend` 目录执行：

   ```bash
   mvn -pl harness-app spring-boot:run
   ```

   健康检查：`http://localhost:8080/actuator/health`。

2. 启动前端：`cd JN-Harness-Java/frontend; npm run dev`，浏览器打开 <http://localhost:5173>。

3. 顶栏展示后端连接状态：**后端未启动时**页面仍可打开，会显示离线横幅与启动指引，各面板展示 `StatePanel` 错误态与重试按钮，不会白屏。

4. 后端就绪后点击顶栏“初始化演示数据”（`POST /api/console/demo/seed`，幂等），概览页展示各能力域计数与最近执行。

5. 通过左侧导航进入八大面板（Agent、治理、LLM、记忆与知识、会话、评测、可观测、协议），每个面板均可独立刷新与触发预置场景。
6. 进入「大模型配置」（`/models`）配置自定义模型并切换平台默认调用模式，详见第 5、6 节。

**CORS**：后端默认 `HARNESS_CONSOLE_ALLOWED_ORIGINS=http://localhost:5173,http://127.0.0.1:5173`。如果改了前端端口或使用自定义 `apiBaseUrl`，需同步调整后端允许来源，或在前端 `.env.local` 启用 `VITE_HARNESS_USE_PROXY=true` 走 Vite 同源代理。

## 5. 大模型配置与管理页（`/models`）

左侧导航「大模型配置」（也可从概览快捷入口或输入区 `ModelPicker` 底部「管理大模型配置」进入）用于按租户管理自定义大模型 Provider 与 API Key。配置由后端保存在本机 JSON 文件：`harness.console.model-config-file`（环境变量 `HARNESS_CONSOLE_MODEL_CONFIG_FILE`，默认 `${java.io.tmpdir}/jn-harness-local/console-model-configs.json`）。

**Provider 预设**：

| provider | 默认 `baseUrl` | 说明 |
| --- | --- | --- |
| `deepseek` | `https://api.deepseek.com/v1` | 真实 Provider，需自备 API Key |
| `qwen` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 真实 Provider，需自备 API Key |
| `openai-compatible` | 必填（需自行填写） | 任意 OpenAI 兼容服务，显式 `baseUrl` 覆盖内置默认地址 |
| `sglang-triton` | `http://localhost:8000/v1` | 自托 SGLang / Triton |
| `local-stub` | `stub://local` | 内置确定性桩，免 API Key、不访问外网，适合离线演示 |

**使用要点**：

- **`local-stub` 免 Key 演示**：新建/编辑弹窗选择 `local-stub` 时无需填写 API Key；启用后可在 `ModelPicker` 选择，Agent 执行与 LLM 对话调试请求命中该配置对应的自定义逻辑模型 `custom:<tenantId>:<configId>`（后端 `console-user-<configId>`）。
- **真实 Provider 使用**：选择 `deepseek`、`qwen`、`sglang-triton` 或 `openai-compatible` 时需填写 API Key（`openai-compatible` 还需填写 Base URL），保存后可点击行内「测试连接」验证连通性，结果展示 `ok`、耗时、实际模型或 `errorCode`/`message`（不回显 API Key 明文）。
- **API Key 只写入与掩码**：输入框为密码型，提交或关闭弹窗即清空；编辑时留空保留原 API Key；列表与详情只展示 `maskedApiKey`（长度 ≥ 8 为前 4 位 + `…` + 后 4 位，否则 `****`；无 Key 时显示「未设置」）；不写入 `localStorage`、URL 与日志。
- **仅本地演示、勿写入共享环境**：API Key 以明文保存在后端本机 JSON 文件（默认系统临时目录，不纳入 Git）；该能力仅用于本地演示与测试，请勿在共享或生产环境写入真实密钥，生产环境应改用密钥托管并前置鉴权。
- **生命周期与隔离**：同租户名称唯一（重名 409）、跨租户不可见（404）；行操作支持测试连接、编辑、启用/停用与删除（二次确认）；停用/删除或改为 `local-stub` 会注销对应路由；当前选中的自定义模型失效时 `ModelPicker` 自动回退「平台默认」并提示「所选模型已停用或删除，已切换为平台默认」。

**输入区模型选择器（`ModelPicker`）**：Agent 执行与 LLM 网关闭话调试输入区右下角均提供模型选择入口。弹出层支持按名称/模型/Provider 搜索、按 Provider 过滤、`最近使用`/`我的模型`/`平台默认` 分组、当前项勾选、键盘 ↑/↓/Enter/Esc；无匹配显示「没有匹配的模型」；无启用配置时显示空态与「前往配置大模型」；底部固定「管理大模型配置」链接到 `/models`。选中自定义模型时 Agent 请求体携带 `logicalModel=custom:<tenantId>:<configId>`，LLM 对话调试的 `logicalModel` 与选择器双向绑定（选择「平台默认」恢复内置逻辑模型）。最近使用与选中值按租户存入 `localStorage`（`harness:model-config:recent:<tenantId>` / `harness:model-config:selected:<tenantId>`），不包含任何 API Key。

## 6. 平台默认调用模式

`/models` 页面顶部「平台默认调用模式」设置区用于切换平台默认调用方式（`GET/PUT /api/console/llm/mode`）：

| 模式 | 说明 |
| --- | --- |
| `stub` | 平台默认调用使用内置本地确定性模型桩（离线可演示） |
| `openai-compatible` | 平台默认调用统一路由到所选远端配置：后端注册固定后端 `platform-remote`，重绑 6 个内置逻辑模型的默认/场景/降级后端 |

要点：

- **全局生效且仅影响平台默认调用**：该设置为进程级全局开关（非租户隔离），仅决定「平台默认」调用（Agent 未指定模型、会话命令、评测、LLM 面板选择内置逻辑模型等）；对话框通过 `ModelPicker` 显式选择的 `custom:` 模型不受影响。
- **`harness.llm.mode` 仅首次启动默认**：`application-local.yml` 中的 `harness.llm.mode` 只在没有持久化模式设置时作为首次启动默认；前端保存后以持久化文件为准，重启不再回退到 yml 值。
- **持久化文件**：`harness.console.llm-mode-file`（环境变量 `HARNESS_CONSOLE_LLM_MODE_FILE`，默认 `${java.io.tmpdir}/jn-harness-local/console-llm-mode.json`），内容为 `{mode, platformModelConfigId, updatedAt}`。
- **远端模式校验**：下拉仅列出当前租户已启用且非 `local-stub` 的配置；无可用配置时禁用保存并提示「请先创建并启用非本地桩配置」与「新建配置」入口；保存失败按统一错误体展示 `errorCode`/`message`/`traceId`。
- **自动回退**：当前平台远端配置被停用、删除或改为 `local-stub` 时，后端先自动回退 `stub` 并写入 `LLM_MODE_FALLBACK` 审计，手动切换写 `LLM_MODE_CHANGED`（审计 `detail` 不含 API Key）；前端刷新时重新 `loadMode()` 并展示回退提示。
- 切换模式后后端会清空语义缓存（`SemanticCache.clearAll()`），避免旧模式下缓存的确定性桩答案在远端模式下命中或反之。
- **更新当前平台远端配置即时生效**：在 `/models` 编辑当前作为平台远端的配置（修改 `model`/`apiKey` 等）并保存后，后端会即时重绑 `platform-remote`、清空语义缓存并写入 `LLM_MODE_REBOUND` 审计，无需重新切换平台默认调用模式。

## 7. 目录结构

```
frontend/
  index.html  package.json  vite.config.ts  tsconfig.json  tsconfig.node.json  .env.example
  src/
    main.ts  App.vue
    config/env.ts                 // 构建期注入配置 + 默认值 + localStorage 运行时覆盖
    router/index.ts               // 概览、八大面板与 /models 懒加载路由
    api/                          // http.ts（fetch 封装与错误解析）、sse.ts（SSE 客户端与 Last-Event-ID 续传）、
                                  // console.ts（/api/console/**）、protocol.ts（MCP/A2A/AG-UI/SSE）、types.ts
    stores/                       // context（租户/角色/连接/概览/场景）、modelConfigs（自定义模型配置、选中项与平台调用模式）与各面板 store
                                  // agent / governance / llm / memoryKnowledge / sessions / evaluation / observability / protocol
    composables/useAsyncResource.ts
    layouts/AppShell.vue          // 侧栏导航、顶栏上下文、连接状态徽标、设置抽屉与演示数据初始化
    components/common/            // StatePanel、JsonViewer、KeyValueList、StatusTag、EChart、EventTimeline、RingFlow
    components/ModelPicker.vue    // 输入区模型选择器（搜索/Provider 过滤/分组/键盘/平台默认/管理入口）
    views/                        // OverviewView、ModelConfigView（/models 管理页与平台默认调用模式设置区）与八大面板视图
    styles/                       // base.css、panels.css（仅系统字体与本地颜色变量，无外部资源）
  tests/                          // Vitest 用例（http / sse / resource / context.store / api / common.components / overview.view /
                                  // modelConfigs.store / modelPicker / modelConfigView / agent.store / protocol.store / memoryKnowledge.store）
```

## 8. 预置演示场景

场景统一通过 `POST /api/console/demo/scenarios/{scenarioId}` 触发（首次触发前会自动幂等 seed 演示数据；未知场景返回 404 统一错误体）。前端在概览页与各面板提供对应按钮。

| scenarioId | 用途 | 关键返回 |
| --- | --- | --- |
| `l3-block` | 对 L3 演示工具 `console_l3_wipe_tool` 发起判定模拟 | `decisionId`、`errorCode=TOOL_L3_FORBIDDEN`、`hitRing=2:registration` |
| `ring-short-circuit` | 对 L1 汇点工具携带 `tainted=true` 判定 | `decisionId`、`hitRing=7:taint-sink`、`FORBIDDEN` |
| `credential-replay` | 凭据签发 → 正常核销 → 重复核销 → 篡改参数核销 → 原参数核销 | 各步状态 `CONSUMED/CREDENTIAL_REPLAYED/CREDENTIAL_MISMATCH`、`credentialId` |
| `approval-flow` | 创建两个 PENDING 审批任务并分别批准/拒绝 | `approvalIds`、状态流转 |
| `memory-cleanup` | 清理演示租户的记忆并生成清理报告 | `MemoryCleanupReport`（含 `auditRecordId`、`status=COMPLETED`） |
| `eval-regression` | 发布 PROMPT 变更并触发回归评测门禁 | `changeId`、`taskIds`、`reportIds`、`blocksRelease` |
| `protocol-approval` | 启动脚本化 AG-UI L2 审批运行 | `executionId`、`agentId`、`taskId`（随后订阅事件流等待 `approval.waiting` 并发命令） |
| `sse-resume` | 生成带事件历史的执行供 `Last-Event-ID` 续传演示 | `executionId`、`eventCount`、`lastEventId` |
| `report-generation` | 触发一次完整多轮 Agent 执行（季度经营报告） | `executionId`、`traceId` |
| `a2a-chain` | 触发 A2A 多 Agent 链式协同 | `chainId`、`taskIds` |

## 9. 测试

```powershell
npm run test        # Vitest（jsdom）
npm run typecheck   # vue-tsc + tsc
npm run build       # 生成 dist/
```

主要用例：

- `tests/http.spec.ts`：默认请求头、令牌头、错误 JSON 解析、超时与取消
- `tests/sse.spec.ts`：SSE 帧解析、多行 `data`、`Last-Event-ID` 重连、`seq` 去重、终态结束
- `tests/resource.spec.ts`：`useAsyncResource` 过期响应保护、加载/空/错/重试状态机
- `tests/context.store.spec.ts`：上下文默认值、租户/角色切换与场景状态
- `tests/api.spec.ts`、`tests/common.components.spec.ts`、`tests/overview.view.spec.ts`：API 封装、公共组件与概览视图
- `tests/modelConfigs.store.spec.ts`：租户切换重载、最近使用 `localStorage`、选中项停用/删除自动回退、平台调用模式加载/保存与回退提示状态
- `tests/modelPicker.spec.ts`：搜索与 Provider 过滤、分组与当前项勾选、键盘 ↑/↓/Enter/Esc、选择事件、空态与管理入口
- `tests/modelConfigView.spec.ts`：平台默认调用模式设置区（模式切换、远端配置筛选、无可用远端配置时禁用保存并引导新建、保存成功刷新、错误展示与自动回退提示）
- `tests/agent.store.spec.ts`：Agent 提交执行超时策略（默认 180s、按请求体 `timeoutMs` 加余量取较大值、显式覆盖、成功提交刷新历史）
- `tests/protocol.store.spec.ts`：AG-UI 结果卡片状态随运行列表刷新（运行完成/审批确认后状态同步、无匹配时保持快照）
- `tests/memoryKnowledge.store.spec.ts`：记忆清理成功后同步刷新知识概览，清理失败不刷新

当前共 13 个测试文件、121 个 Vitest 用例。

## 10. 常见问题

- **页面显示“后端离线”**：确认后端已在 8080 启动，且 `VITE_HARNESS_API_BASE_URL` 指向正确地址；也可先执行 `./scripts/start-local.ps1`。点击横幅或面板中的“重试”即可恢复。
- **所有请求返回 401（`AUTH_FAILED`）**：后端设置了 `HARNESS_SERVICE_TOKEN`，而前端 `.env.local` 未配置相同令牌。环境变量在 `npm run dev` 启动时注入，修改后需重启开发服务器。
- **浏览器报 CORS 错误**：确认后端 `HARNESS_CONSOLE_ALLOWED_ORIGINS` 包含当前前端来源（如 `http://localhost:5173`），或在前端启用 `VITE_HARNESS_USE_PROXY=true` 走同源代理。
- **开发端口被占用**：Vite 会自动切换端口；切换后若未启用代理，需把新地址加入后端 `HARNESS_CONSOLE_ALLOWED_ORIGINS`。
- **SSE 事件流无数据或中途断开**：事件流基于 `fetch` 流式读取；在协议面板可手持 `Last-Event-ID` 演示断线续传，Agent 面板的历史执行也支持重放与续传。
- **跨租户读取 Trace 返回 404 / FORBIDDEN**：非 `PLATFORM_AUDITOR` 角色跨租户读取属预期行为；在设置中把角色改为 `PLATFORM_AUDITOR` 再重试即可看到放行与审计记录。
- **重启后端后演示数据与演示 Agent 是否还在**：演示数据初始化标记持久化在 `harness.console.demo-seed-file`（缺省 `${java.io.tmpdir}/jn-harness-local/console-demo-seeds.json`），重启后概览仍为已初始化，并自动重建演示 Agent 与演示工具的内存注册；若删除该文件且存储目录中无演示文档，重新点击“初始化演示数据”即可幂等重建。
- **自定义模型测试连接失败**：检查 Provider、Base URL、模型名与 API Key 是否正确；`local-stub` 免 Key 且不访问外网，可用于离线验证。测试结果不会回显 API Key 明文。
- **平台默认调用模式保存后重启又变回 `stub`**：确认 `harness.console.llm-mode-file` 指向的目录可写；若所选远端配置在重启前已停用/删除/改为 `local-stub`，后端会按设计自动回退 `stub` 并写回退审计。
