# RabbitMQ公共接入验证

日期：2026-12-09；A0-S07。工作区包含其他窗口未提交增量，未提交/推送或重置任何成果。本文件区分负责人终端证据与A实际执行的命令，不把前者冒称为Agent测试。

## 前次尝试（阻塞时，历史）

开工发现deploy/compose.mq.yml和scripts/Use-LocalRabbitMq.ps1均不存在；C的RabbitOutboxTransport与显式开关MQ IT已存在，客户端依赖已在上轮按请求补齐。V6已由C写入，A没有改SQL。既有medslot-a-postgres-1健康，未清理其卷。

| 命令/核验 | 退出码/结果 |
|---|---|
| docker pull rabbitmq:4.4.1-alpine | 1 / FAIL：Get https://registry-1.docker.io/v2/，net/http: TLS handshake timeout |
| scripts/Initialize-LocalRabbitMq.ps1 | 0 / PASS，新建本地忽略凭证，不输出值 |
| 捕获Use-LocalRabbitMq.ps1输出并检查环境长度 | 0 / PASS，输出条数0、密码长度64（不记录值） |
| 再次初始化、对照前后文件哈希 | PASS，拒绝覆盖且文件不变，不记录哈希值 |
| MQ_PORT=not-a-port时加载 | PASS，拒绝；验证后清除此临时变量 |
| git check-ignore deploy/.secrets/mq_password | 0 / PASS |
| docker compose -p medslot-mq-a -f deploy/compose.mq.yml config --quiet | 0 / PASS |
| 容器启动/健康/版本/真实AMQP连接/重启持久性 | NOT RUN，受下载失败阻塞 |

没有重试拉取、切换镜像源、复用旧3.8镜像、修改代理/TLS或安装宿主软件。该轮镜像标签只是配置目标，尚无已运行版本或digest证据；MQ开关测试未运行，不能报告C1-S03发布功能通过。

## 负责人手动部署（负责人终端证据，2026-12-09）

负责人按请求在当前主机手动执行并反馈：

| 项目 | 反馈 |
|---|---|
| docker pull rabbitmq:4.4.1-alpine | 退出0，拉取成功 |
| docker compose -p medslot-mq-a -f deploy/compose.mq.yml up -d --wait | 退出0，容器healthy |
| rabbitmq-diagnostics -q server_version | 4.4.1 |
| 端口映射 | 127.0.0.1:55672->5672 |

以上是负责人终端证据；A未执行首次pull/启动，不把它们写成Agent命令结果。负责人明确未重新初始化密码、未删除卷；A续验沿用同一容器、同一secret文件和同一命名卷，后续仅执行stop/up重启持久性测试，见下表。

## A续验实际执行（2026-12-09）

前提：使用既有deploy/.secrets/mq_password与medslot-mq-a_mq_data卷；未运行Initialize-LocalRabbitMq.ps1、未down -v、未改密码。加载脚本时仅点源Use-LocalRabbitMq.ps1，不打印环境变量或密码。

| 命令/核验 | 退出码/结果 |
|---|---|
| docker ps / docker inspect medslot-mq-a-rabbitmq-1 | PASS：容器running/healthy；image rabbitmq:4.4.1-alpine；仅发布127.0.0.1:55672->5672，无管理端口；Compose label project=medslot-mq-a且config file指向deploy/compose.mq.yml；网络medslot-mq-a_default；挂载medslot-mq-a_mq_data:/var/lib/rabbitmq |
| docker image inspect rabbitmq:4.4.1-alpine | PASS：Image ID sha256:8ca3db783fe10b6d09f4b4b97a73d7e75adaf1919f72691972f1179419a46474；RepoDigest rabbitmq@sha256:c71e1fed771e837b535e8dc6f54f09b6048190b71e85003d02afc07e6542f0df |
| docker exec ... rabbitmq-diagnostics -q server_version | 0 / 4.4.1 |
| docker exec ... rabbitmq-diagnostics -q listeners | PASS：AMQP 5672；15692 Prometheus/25672仅容器内监听；未发布rabbitmq_management UI端口 |
| docker compose -p medslot-mq-a -f deploy/compose.mq.yml config --quiet | 0 / PASS |
| 真实AMQP连接探针（JDK21.0.7，amqp-client5.25.0） | 0 / `AMQP_OK host=127.0.0.1 port=55672 user=medslot vhost=/ publishConfirm=true consumeRoundTrip=true brokerVersion=4.4.1` |
| docker logs --tail 8 medslot-mq-a-rabbitmq-1 | PASS：`User 'medslot' authenticated successfully`，随后`authenticated and granted access to vhost '/'`；未输出密码 |
| compose stop 后 compose up -d --wait | 0/0；容器重建但复用medslot-mq-a_mq_data，healthy；secret文件LastWriteTime不变、长度64；再次执行AMQP探针仍为AMQP_OK、版本4.4.1；未down -v |

AMQP探针使用一次性exclusive auto-delete临时队列，流程为：连接→建channel→服务端命名队列→confirmSelect→发布持久消息→waitForConfirmsOrDie→basicGet并逐字节比较body。它证明真实认证、vhost授权、发布确认和消费回环，不创建业务exchange/queue，也不替代C的Outbox故障测试。探针源码仅放在已忽略的backend/medslot-infrastructure/target/mq-connectivity-probe/，未加入生产源码或提交。

## 结论与会话边界

- A0-S07环境验收PASS：容器与项目/网络/卷正确，运行版本4.4.1，仅loopback发布AMQP，真实AMQP认证/发布确认/消费回环通过，stop/up后卷与secret保留且可重新认证连接。
- 未验证：C1-S03的10项真实MQ发布/故障测试（Confirm丢失、return、重复、连接失败等）仍须由C显式开启`-Dmedslot.mq.it=true`执行；本轮不将F15/C4标为VERIFIED，也不批准Job/K4。
- 未重跑Java回归：本轮未改Java/SQL源码；上轮公共`-Ppostgres-it verify`退出0，45单测（domain42+health3）与13 PG/HTTP IT通过、10 MQ IT明确跳过。AMQP探针是环境命令，不计入JUnit测试数。
- 限制：单节点本地非TLS，无HA/生产安全结论；secret仍是受工作区/宿主权限保护的本地明文文件；未启用rabbitmq_management UI，15692仅为容器内Prometheus监听且未发布。该环境仅用于合成数据联调。
- 复验入口见[部署说明](../../deploy/README.md)，设计与风险矩阵见[RabbitMQ隔离测试环境](../项目设计/RabbitMQ隔离测试环境.md)。

## 复验命令（脱敏）

以下命令不打印secret；`Use-LocalRabbitMq.ps1`只静默设置`MEDSLOT_MQ_*`。若执行策略阻止点源，可在当前进程临时`Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass`，不要改机器级策略。

```powershell
docker ps --format '{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}'
docker inspect medslot-mq-a-rabbitmq-1 --format '{{json .Config.Labels}}'
docker exec medslot-mq-a-rabbitmq-1 rabbitmq-diagnostics -q server_version
docker compose -p medslot-mq-a -f deploy/compose.mq.yml config --quiet
. ./scripts/Use-LocalRabbitMq.ps1
# C的真实发布/故障测试；A本轮未执行，当前NOT RUN：
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-infrastructure -Ppostgres-it '-Dmedslot.mq.it=true' '-Dit.test=OutboxPublisherRabbitIT' verify
```

A的AMQP探针源码在`backend/medslot-infrastructure/target/mq-connectivity-probe/MqConnectivityProbe.java`（target已忽略，非生产源码）；其编译运行使用JDK21与amqp-client5.25.0，结果见上表。
