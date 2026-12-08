# Agent B 工作与交接记录

更新：2026-12-08。角色：C2 检索、C3 组合调度与恢复算法。依据[开发手册第 5–7 节](../DEVELOPMENT_HANDBOOK.md)。当前没有执行窗口领取记录或实际算法/集成成果，G0–G6 均未通过。

| 工作包 | 当前状态 | 下一动作/上游 |
|---|---|---|
| B0 | NOT_STARTED | 核对时间/快照/Plan/结果范围契约，向 A/C 提交需求；设计 oracle/seed/原生库核验 |
| B1 | NOT_STARTED | G0 后精确候选/参考算法；真实 SQL 需 A1 |
| B2 | NOT_STARTED | B1+A2 真实版本事件+C1 后做 BitSet/Bitmap/投影/回源 |
| B3 | NOT_STARTED | B1 精确候选即可先做模型/Verifier，真实组合交易需 G2；不强制先等 B2 优化 |
| B4 | NOT_STARTED | B3+A4 事故事实契约，做影响图/扩张/冻结/多事故 |
| B5 | NOT_STARTED | B4+C2+已确认恢复语义，交接 A5 真正发布 |
| B6 | NOT_STARTED | 各包持续性质/性能/仿真，最后 R2/R3 与后端验收 |

待接收：A 的合法快照/版本/写接口和实际事故，C 的执行权与事件。待交付：精确候选、Plan/digest/范围/状态、独立 Verifier、恢复建议、求解诊断/只读 What-if。正式资源/审批写入必须走 A，不重做任务引擎。

每包追加基线、契约版本、真实命令/终态/原始结果、教学和移交记录。纯算法/fixture PASS 不算真 SQL/预约/事故恢复完成；当前均 NOT RUN，无 revision。Docker 环境需要手动配置时停相关执行并反馈；本阶段不做前端。
