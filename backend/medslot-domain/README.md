# 领域计算与验证

生产代码无Spring/数据库/Redis/OR-Tools依赖。availability负责精确区间及单检查时间计算，scheduling目前提供单患者有限候选可行性参考搜索、基线/最多K方案枚举、独立时间见证校验及原始服务时间指标，不代表权威预约或完整业务Verifier。

从仓库根、使用JDK21运行统一模块测试：

```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain test
```

根构建由A维护。业务阅读见[多项检查怎样排在一起](../../docs/项目学习/预约业务/多项检查怎样排在一起.md)，当前测试证据及边界见[有限候选调度验证](../../docs/验证记录/B3-S01-有限候选组合调度.md)。搜索最坏随候选数乘积增长，预算协作检查不是硬实时保障；生产服务的输入限制与执行隔离尚未在本模块实现。
