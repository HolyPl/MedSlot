# Inbox本地消费适配器

使用现有DataSource和RabbitMQ依赖，无额外运行服务。`new TransactionalInbox(ds,trustedTenant,consumerId,acceptedEventType,maxFailures,effect)`；effect仅用传入JdbcTemplate做本地SQL，不开其他连接/事务、不调用网络。

每次 `consumeOne(channel,queue)` 最多basicGet一条：EMPTY/APPLIED/DUPLICATE/RETRY/REJECTED。成功返回前已经commit并发出ACK；ACK失败异常向上抛出，调用方关闭channel等待重投，不能盲目重做外部副作用。trustedTenant、consumer、类型与queue均由可信Java配置提供，无动态模型代码工具。

测试（仓库根，JDK21及已有PG/MQ）：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
. ./scripts/Use-LocalPostgres.ps1
. ./scripts/Use-LocalRabbitMq.ps1
mvn -o -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it '-Dmedslot.mq.it=true' '-Dit.test=TransactionalInboxRabbitIT' verify
```

不带显式MQ开关会skip，不计验收。测试创建唯一it_UUID schema和it.inbox.*队列，只清理自身资源。V10由A分配，现有db/outbox位置已纳入迁移。正文不作为错误日志/失败账本保存，失败账本只含摘要和固定原因；不提供原文重放或正式DLQ。详细行为与局限见项目设计/消费去重与同事务副作用.md及项目学习/可靠执行/已提交的业务变更怎样送到后台.md。

接入边界：实例固定tenant与acceptedEventType，需专用/正确隔离路由队列；不得直接接多租户混合共享队列，否则不匹配的合法消息也会被拒绝。正式路由分派与受信来源认证另由业务接入完成，测试队列不代表该能力已有。
