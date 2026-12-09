# 同事务事件记录

内部Java入口：`TransactionalOutbox.append(trustedTenantId,eventId,envelopeJson)`。必须在同一DataSource的Spring JDBC事务中调用，不能自行开连接。完整事件/业务授权由调用方先校验；本端口不是公共认证入口。

隔离测试（仓库根，JDK21）：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
. ./scripts/Use-LocalPostgres.ps1
mvn -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it verify
```

需本机项目PG已启动，脚本只在进程环境载入已有秘密，不回显。测试只清理自身it_UUID schema。V2在db/outbox下，当前生产DatabaseMigrations默认只扫db/migration；正式接入由A确认追加location，不复制/重编号已执行脚本。测试明确同时扫描两者。未接MQ，无投递/重试/清理能力。

当前工具进程Wrapper曾在启动时报NullArray；同版本现有Maven3.9.9运行成功。默认Maven缓存路径写权限不足，通过正常提权并指定已有用户缓存解决，未改全局settings/凭据。

设计与风险矩阵：[同事务设计](../../../../../../../../../docs/项目设计/业务变更与待发送事件.md)。

## 发布者接入与复现（C1-S03，当前待MQ验证）

新增V6由A分配；不修改V2。OutboxDeliveryStore构造需DataSource和最大尝试次数；OutboxPublisher构造需store、RabbitOutboxTransport、lease与backoff。调用`tick(batchSize)`进行一次有界扫描，不能在Spring业务事务内调用。当前是可嵌入发布组件，没有擅自创建Worker/Job调度服务或对外发布接口。宿主Worker调度后续接入；人工FAILED重放接口尚未实现。

RabbitOutboxTransport需预配置ConnectionFactory、exchange/routingKey和confirm timeout。对既有可路由且持久化的拓扑发持久消息；不在库内自动创建未知业务队列。传输每消息新连接/channel以明确关联return/confirm，易于验证但连接成本高；未来优化需性能证据，不声称当前吞吐。消息eventId/body重发不变，tenant头仅作路由上下文而不授予消费权限。

真实MQ测试仅显式`-Dmedslot.mq.it=true`启用；不启用时标记SKIPPED，不能计作成功。测试入口OutboxPublisherRabbitIT，所需环境MEDSLOT_MQ_HOST/PORT/USER/PASSWORD由A的隔离部署入口提供。Java21及PG环境同上；在已加载MQ环境后：

```powershell
mvn -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it -Dmedslot.mq.it=true verify
```

仅在测试自己创建的it.* exchange/queue与it_UUID PG schema上注入故障/清理，不更改其他工作区数据。lease过期通过SQL受控推进，非随机sleep；confirm后failpoint抛Error中断tick，绕开正常失败清理，验证扫描恢复会重复发布。它是确定故障窗口测试，不等于真实操作系统进程kill或生产HA。

### C1-S03 当前验证边界

2026-12-09：A0-S07完成后，在真实RabbitMQ 4.4.1上运行10项`OutboxPublisherRabbitIT`全部PASS（wrapper入口10.40s）；`medslot-infrastructure`全量IT 18项（DB4+store3+MQ10+事务1）连续3次PASS，MQ类修复后连续10次10/10。

重复运行曾暴露测试偶发失败：Docker Desktop的PG `clock_timestamp()`会回退（实测5万次采样2次，924ms/1799ms），而测试假设插入/失败后立即可领取。修复方式是测试用SQL把`next_attempt_at`显式推进到1分钟前（与lease到期同一做法），产品代码不变；真实时钟回退只让重试延后，不丢事件。完整结果、失败时序和边界唯一见[docs/验证记录/C1-S03-发布确认与失败重发.md](../../../../../../../../../docs/验证记录/C1-S03-发布确认与失败重发.md)。

仍未实现：消费Inbox/ACK、正式业务拓扑/消费者、进程kill与Broker整机故障、人工FAILED重放；不宣称Exactly Once。
