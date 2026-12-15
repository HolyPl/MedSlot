# 持久定时触发

`DurableTimer.create/cancel`只能加入调用方同DataSource事务；`scan(1..100)`自己拥有短事务，把到期WAITING改为FIRED并写Outbox。FIRED不是业务执行完成。调用方持续调度扫描与既有Publisher才有进展；当前未装配自动Worker，无真正Hold释放。

V13由A统一分配，扫描目录沿用db/outbox。完整身份/对象授权与事件契约校验由受控Java业务调用方负责；不暴露通用HTTP/任意SQL入口。设计、时钟/毒记录/取消边界见[设计](../../../../../../../../../docs/项目设计/持久定时记录与到期触发.md)。

仓库根目录，现有隔离PG/MQ运行后执行（不输出凭证）：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
. ./scripts/Use-LocalPostgres.ps1
. ./scripts/Use-LocalRabbitMq.ps1
mvn -o -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it '-Dmedslot.mq.it=true' verify
```

DurableTimerIT测试真实PG事务/并发；DurableTimerRabbitIT测试合成timer→Outbox→真实RabbitMQ→Inbox→本地效果。仅清理本次it_UUID schema和it.timer.*队列。没有OS进程kill、生产HA、正式Hold回收或性能结论。
