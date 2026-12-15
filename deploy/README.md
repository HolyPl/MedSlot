# 本地 PostgreSQL

固定镜像 postgres:17.9-alpine3.23，项目名medslot-a，独立网络/卷medslot-a_pg_data，默认127.0.0.1:55432，可用PG_PORT覆盖；仅开发合成数据。没有访问既有WSL库。

首次在仓库根创建秘密文件（已有文件不要覆盖；已有卷但秘密丢失应人工恢复，不能重置）：

```powershell
New-Item -ItemType Directory deploy/.secrets -ErrorAction Stop
$bytes=[byte[]]::new(32)
[Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
[IO.File]::WriteAllText((Join-Path (Get-Location) 'deploy/.secrets/pg_password'),[Convert]::ToHexString($bytes))
docker compose -p medslot-a -f deploy/compose.yml config --quiet
docker compose -p medslot-a -f deploy/compose.yml up -d --wait
```

本轮已创建，无需重复执行秘密初始化。POSTGRES_PASSWORD_FILE使用只读secret文件；不使用明文默认密码，不回显秘密，不运行展开的compose config。秘密与缓存被gitignore排除；.env.example只示例端口。

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
. ./scripts/Use-LocalPostgres.ps1
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-infrastructure compile exec:java
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -Ppostgres-it verify
```

第一命令执行实际medslot schema迁移；再次运行应0条。测试在唯一it_UUID schema建合成表并只删除该schema，不清理正式medslot，不使用Flyway clean。默认verify不要求PG，只有显式postgres-it开启真实测试；开启时缺配置/连接失败必须报错而非skip。

停止用docker compose -p medslot-a -f deploy/compose.yml stop；重新up保留卷。不要down -v或更换secret重置已有卷。本轮保留容器供C联调，512MiB限制。该角色是项目专用迁移/测试管理员，不是未来业务运行的最小权限账号；A1引入业务时另行落实最小权限与可信身份。Server当前未自动接入DB，健康UP不代表DB。

C交接：模块backend/medslot-infrastructure，包com.medslot.infrastructure.database。DatabaseMigrations.environmentDataSource读取MEDSLOT_DB_URL/USER/PASSWORD；生产迁移schema=medslot。事务用同一个DataSource的DataSourceTransactionManager + JdbcTemplate / TransactionTemplate；不得新开连接插入Outbox。参见DatabaseMigrationIT。V1只安装btree_gist；V2/V6由C1-S02/S03实现Outbox，V3–V8由A1业务切片登记；编号只有A分配，已执行SQL不重写。


## RabbitMQ隔离测试入口（A0-S07，环境已验证）

rabbitmq:4.4.1-alpine已由负责人手动拉取并启动medslot-mq-a（pull/up退出0、healthy、server_version 4.4.1、127.0.0.1:55672->5672，负责人终端证据）。A随后完成真实AMQP认证、publish confirm、消费回环和stop/up重启持久性验证；实际运行镜像RepoDigest为rabbitmq@sha256:c71e1fed771e837b535e8dc6f54f09b6048190b71e85003d02afc07e6542f0df。独立项目medslot-mq-a、网络medslot-mq-a_default、卷medslot-mq-a_mq_data；默认仅loopback AMQP，未发布管理/监控端口（容器内15692仅Prometheus监听）。证据见[验证记录](../docs/验证记录/RabbitMQ公共接入验证.md)。

首次secret已创建并忽略，不要重复初始化；新检出且从未启动过该环境时才运行 ./scripts/Initialize-LocalRabbitMq.ps1。已有卷但secret丢失时停止并找负责人恢复，不重新生成密码、不删卷。

```powershell
# 拉取/启动（容器已存在时up会复用命名卷；不要加-v）。
docker pull rabbitmq:4.4.1-alpine
docker compose -p medslot-mq-a -f deploy/compose.mq.yml up -d --wait
docker compose -p medslot-mq-a -f deploy/compose.mq.yml ps
docker compose -p medslot-mq-a -f deploy/compose.mq.yml exec -T rabbitmq rabbitmq-diagnostics -q server_version
# 静默载入MEDSLOT_MQ_*；若执行策略阻止点源，仅对当前进程临时Bypass，不改机器策略。
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
. ./scripts/Use-LocalRabbitMq.ps1
```

脚本静默设置MEDSLOT_MQ_HOST/PORT/USER/PASSWORD，不打印环境变量或连接密码。如端口冲突，先由负责人确认空闲端口，再在同一终端设置MQ_PORT后启动及加载脚本。默认测试用户medslot、vhost /，仅合成测试；不是生产最小权限配置。停止：docker compose -p medslot-mq-a -f deploy/compose.mq.yml stop；保留secret和卷，禁止down -v。

C维护Outbox源码/SQL/发布测试。**V6已唯一分配C1-S03并由C落盘**，V2保持不改；amqp-client依赖由Boot管理。环境已就绪，但C的10项真实MQ故障测试尚未执行（NOT RUN）；C可执行：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
. ./scripts/Use-LocalPostgres.ps1
. ./scripts/Use-LocalRabbitMq.ps1
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it '-Dmedslot.mq.it=true' '-Dit.test=OutboxPublisherRabbitIT' verify
```

默认-Ppostgres-it verify不要求MQ；显式MQ测试按it.UUID创建/清理自己的拓扑。没有正式业务exchange/queue或消费者启用；不批准Job/K4。设计与[验证记录](../docs/验证记录/RabbitMQ公共接入验证.md)记录边界及手动帮助。

当前C发布验证更新：C1-S03显式开启MQ的infra19项（MQ10）已通过，退出0/Skipped0，教材与证据见docs/验证记录/C1-S03-发布确认与失败重发.md。上文NOT RUN如描述早期时点仅为历史，不再代表当前C状态；A默认回归跳过MQ不否定该独立显式结果。

2026-12-09 C1-S04公共汇总已合入：已核对C报告及消费设计/教材入口；C于19:31:52显式MQ infra退出0，34项全执行无跳过（当时DB6/Inbox14/store3/publisher10/事务1）。这是C执行证据，非A本轮默认构建的24项跳过结果；A随后新增迁移测试，不能混算计数。合成本地SQL效果保护切片已验证，非正式业务消费者、完整K4或Job；F15完整业务状态不升级。C2-S01未启动。
