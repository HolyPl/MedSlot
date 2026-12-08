# Agent A 工作与交接记录

更新：2026-12-08。角色：权威业务与交易，兼执行阶段集成负责人。分工以[开发手册第 5 节](../DEVELOPMENT_HANDBOOK.md)为准。当前只是分配计划，尚无执行窗口运行/领取记录，无源码、测试、revision 或门禁通过证据。

| 工作包 | 当前状态 | 下一动作/上游 |
|---|---|---|
| A0 | NOT_STARTED | 核对真实 Git/远端、本地文档、未确认 DEFAULT；Docker 优先核验；主持基础契约与 M0 工程 |
| A1 | NOT_STARTED | G0 后做领域/身份/合法 fixture，与 B1/C1 并行 |
| A2 | NOT_STARTED | G1、Plan/写接口契约与同事务 Outbox 就绪；Hold/Confirm/回收/回执 |
| A3 | NOT_STARTED | A2 后取消/原子改约/历史/丢响应 |
| A4 | NOT_STARTED | G3 后真实履约和事故事实；向 B4 交接 |
| A5 | NOT_STARTED | 审批/工单可先准备，正式恢复发布需 G4 上游与具体授权规则 |
| A6 | NOT_STARTED | A3+B3+C2/C3 的真实候补链 |
| A7 | NOT_STARTED | 各包持续安全/负载/教学，最后 R1 与后端聚合验收 |

待接收：C 的同事务 Outbox/Fence/定时协议，B 的 Plan/Verifier/恢复建议。待交付：可信身份、领域快照/版本、交易回执、履约事故、审批/提交闸门。公共构建/迁移/Compose 和聚合文档由 A 协调整合，不能覆盖 B/C 未提交内容。

指定远端 `https://github.com/HolyPl/MedSlot.git` 的连接器访问已修复，确认私有仓库、main 默认分支、写权限和上传前空分支；负责人已授权上传项目文档。本地仍非 Git 仓库，A0 须核对上传后的 main 基线，不能另建无关历史再强推。Docker 可用性尚未核验，没有发现具体缺失；需负责人手动配置时按 AGENTS 立即停止相关执行并反馈。

每次交接追加工作包、基线/契约版本、文件、真实命令/退出码/终态证据、教学/追踪更新、移交对象和阻塞。当前全部业务测试 NOT RUN，不做前端。
