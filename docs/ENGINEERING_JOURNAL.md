# MedSlot 工程日志

## 2026-12-07 — M0-T01/T02 与 M0-T03/T05/T06 初稿

- **任务/需求**：开始 M0 规格审查和工程初始化规划；覆盖 F01–F22 的追踪建档，不表示任何业务需求已实现。
- **原问题**：新项目需要先核对权威范围、已有文件、核心架构与验收，再进入工程和业务实现。
- **真实现象与证据**：`rg --files`、`Get-ChildItem -Force` 显示初始仅 AGENTS.md、prompt.txt、docs/MedSlot_项目研发交付书.md；`git status --short --branch` 返回非 Git 仓库。交付书 1552 行，解析得到 267 个唯一 Fxx-xx 需求。
- **设计记录**：逐段完整阅读 AGENTS 和规格，建立业务理解、风险表和未确认决策；拟采用规格中的模块化边界而不生成空模块。提前列出 Hold 自版本变化、时钟、恢复目标、跨语言执行权等实施风险，没有实际故障或优化成绩可记录。
- **修改位置**：新增 README、M0_REVIEW、ARCHITECTURE、DEVELOPMENT_PLAN、EVALUATION_PLAN、PROGRESS、本日志、domain/BASELINE、progress/requirements、adr/ADR-001–009 及索引、learning/README 和 INTERVIEW_GUIDE；原有三个文件保留。规格迁移安排在 M0-T04。
- **验证**：完整读取文件；静态核对需求集合/状态、活动文档链接、UTF-8、围栏和原文件哈希。具体核验结论见本次迭代下方记录。无应用构建、业务/集成/压测/故障/模型测试，均 NOT RUN。
- **技术来源**：核对 PostgreSQL 官方 Range/时钟和 OR-Tools 状态说明，链接在 M0_REVIEW；这是设计依据，不是本项目实验结果。
- **未解决**：DEFAULT 未确认；版本/环境/连接方式未核验；规格未迁移、Git 未初始化；工程骨架/Compose/CI/最小健康检查不存在；M0 尚未验收。

### 本轮静态核验结果

PowerShell 内联核验采用 `rg --files -g '*.md'` 枚举、严格 UTF-8 解码、相对链接存在性检查、代码围栏配对、正则提取需求集合并 `Compare-Object`、ADR 状态检查及 `Get-FileHash -Algorithm SHA256`。命令退出码 0：

- PASS：23 份 Markdown 可按 UTF-8 读取，67 个本地文件链接无失效，代码围栏均配对。
- PASS：追踪表与规格的 267 个需求 ID 集合一致，无重复；267 项均 NOT_STARTED，9 份 ADR 均 PROPOSED。
- PASS：AGENTS.md、原交付书、prompt.txt 的 SHA-256 复核无变化；没有创建业务源码、运行配置或 Git 历史。
- NOT RUN：应用构建、数据库/缓存/MQ 集成、远端 CI、业务测试、压测、故障实验和真实模型 Eval。静态检查不代表这些门禁通过。

文档核验结果只说明引用、编码、追踪与原文件保护；不能证明拟定架构正确或业务实现完成。

## 2026-12-08 — M0-T12 后端开发手册与三执行窗口分工

- **需求与授权**：负责人要求按交付书分析功能/技术深度、可并行与串行依赖、分配三个执行 Agent、修改 AGENTS 以读取和维护手册，并优先 Docker、环境需手动配置时停止反馈；补充本阶段不做前端，先完成全部后端。
- **真实基线**：重新核对现有文件及 AGENTS/规格/计划/进度/架构/评测和相关 ADR；本地仍非 Git 仓库，没有应用源码和运行配置。GitHub 连接器 `get_repo(HolyPl/MedSlot)` 返回 404，不能确认权限/分支/历史，未做远端写操作；本地文档工作继续。
- **设计**：A 权威业务/C1/履约/授权提交/候补，B C2/C3/Verifier/恢复算法，C C4/Python C5/Memory/通知/SSE；24 工作包、K0–K8 契约和 G0–G6 交接。准备可并行，真实写入、求解、恢复和 Agent 验收按实际依赖；产品保持单领域 Agent。前端后续而非 OUT。
- **修改**：新增 DEVELOPMENT_HANDBOOK 和三份 Agent 工作记录；按授权修改 AGENTS；追踪表 267 项补唯一主责/协作/工作包，不改业务状态；同步 README、计划、架构、M0 决策补充、评测执行分工、学习索引及 PROGRESS。规格正文和 prompt.txt 保持不变，9 份 ADR 不改为 ACCEPTED。
- **环境边界**：Docker 优先已明确，本轮不检查/启动容器、不安装/升级/配置主机、不访问 WSL 数据库、不调用真实模型。手册写明环境阻塞的脱敏命令/现象、负责人最小手动配置和复验步骤。
- **审查修正**：编写过程中发现 C8 若写作依赖 G6，会与“R5 作为 G6 输入”构成循环，已改为依赖 G5/相关后端切片，向 G6 提供验收证据。这是规划审查，不是虚构线上故障。
- **验证**：文档静态核验和需求/分工/引用完整性结果在下方追加。业务构建、集成、压测、故障、远端 CI、模型 Eval 全部 NOT RUN。
- **限制与下一步**：M0 工程门禁未通过，所有 F 细项和工作包未开始；本次分配不等于执行 Agent 已运行。将手册启动指令分别交给三个执行窗口，从 A0/B0/C0 继续，相关核心 DEFAULT 在实现前确认。

### 本轮静态核验与限制

- PowerShell 内联检查 `rg --files -g '*.md'`、严格 UTF-8 解码/围栏配对/本地链接；规格与追踪 ID/描述/状态逐项比较，检查唯一主责及工作包存在性，核对手册 22 组功能数量与 24 个工作包定义；`Get-FileHash -Algorithm SHA256` 复核原交付书/prompt，检查 9 份 ADR 均 PROPOSED。
- PASS：27 份 Markdown、97 个本地链接无失效；267 项描述与规格一致，无遗漏/重复，全部 NOT_STARTED/NOT RUN，唯一主责 A=122/B=53/C=92，引用的工作包均已定义。22 组功能数量一致；原交付书/prompt 哈希未变，9 份 ADR 未擅改批准状态。
- 图检查脚本首次 FAIL：PowerShell 展开嵌套数组使边变为字符串，出现误报。修正为带 From/To 字段的边对象后二次退出码 0：18 节点/30 边，拓扑检查 PASS；这是静态检查脚本修正，不是项目运行故障。表格中的准备/联调条件同时人工核对，C8 结果作为 G6 输入，不反向等待 G6。
- `rg` 复核当前手册/AGENTS/README/计划/架构/进度的前端暂缓与 Docker 优先表述；所有真正执行工作包仍 NOT_STARTED。M0-T12 的 VERIFIED 仅指文档交付，不改变业务状态或工程门禁。
- NOT RUN：任何业务构建、容器/数据库/缓存/MQ 集成、HTTP 压测、故障实验、远端 CI 或真实模型 Eval；未运行环境检查/启动/安装命令，未提交或推送。

## 2026-12-08 — GitHub 授权修复与文档上传

- 负责人明确授权上传 AGENTS.md、README.md 和 docs 下项目文档；不包含 prompt.txt、凭证或其他本地文件。
- 原 GitHub App 截图为 Cloudflare；负责人安装并授权 ChatGPT Codex Connector 后，get_repo 成功返回私有仓库 HolyPl/MedSlot、默认分支 main 和 push 权限，branches 查询返回空列表。
- 本次使用连接器创建首批文档提交并独立读取远端核对，同步当前连接状态；不改需求状态、ADR 批准状态或交付书正文。本地未 git init，Windows Git/凭证问题未宣称修复。
- 上传范围为 27 份 Markdown，执行前核对 UTF-8、本地链接和明显秘密格式。最终提交 SHA、文件集合和内容一致性以远端独立读回结果为准；任何失败不得记录为成功。
