# RabbitMQ隔离测试环境

A0-S07，2026-12-09。公共环境由A维护；Outbox实现、V6及发布故障测试由C维护。依据决策006已确认的RabbitMQ传输窄范围，不批准Job/K4。配置已实现并静态验证；负责人手动拉取/启动后，A已完成运行版本、真实AMQP认证/发布确认/消费回环与重启持久性验证。C1-S03的Outbox故障测试仍待C执行，本环境通过不等于发布功能或C4验收通过。

## 边界与配置

独立文件deploy/compose.mq.yml、项目名medslot-mq-a，避免启动/停止MQ影响medslot-a的PG。固定rabbitmq:4.4.1-alpine标签；该版本属于官方当前社区支持系列，依据[发布信息](https://www.rabbitmq.com/release-information)。实际运行镜像为rabbitmq@sha256:c71e1fed771e837b535e8dc6f54f09b6048190b71e85003d02afc07e6542f0df（本地Image ID sha256:8ca3db783fe10b6d09f4b4b97a73d7e75adaf1919f72691972f1179419a46474），运行版本4.4.1。不是复用宿主旧3.8实例，也不是升级宿主软件。

仅127.0.0.1:55672映射AMQP5672，可用MQ_PORT覆盖；无管理端口或管理插件需求。独立默认网络和mq_data卷、稳定hostname、768MiB限制。健康检查check_running用于节点就绪，不能代替真实认证/AMQP测试。单节点本地非TLS配置仅用于合成数据联调，不提供生产HA或生产安全结论。

Initialize-LocalRabbitMq.ps1使用加密随机32字节生成64位hex密码，以CreateNew写入已忽略的deploy/.secrets/mq_password；已有文件拒绝覆盖。Compose挂载secret，启动时在容器内部读入默认用户密码，Compose文本与Docker配置不包含明文值。Use-LocalRabbitMq.ps1仅载入MEDSLOT_MQ_HOST/PORT/USER/PASSWORD，校验端口和凭证格式，不回显。凭证仍是本地明文文件，拥有工作区/宿主权限的用户可读取，不能把本地secret机制当加密存储。

首次空卷初始化使用medslot测试用户和默认vhost /；凭证/卷需要一起保留，重启不会重设已有用户密码。不得因认证失败生成新secret、删卷或改密码。A的连接验收只使用一次性exclusive auto-delete临时队列；C的测试拓扑按it.UUID创建，清理只针对其唯一exchange/queue；本环境不冻结正式业务路由。V6已分配C并由C写入db/outbox，A不代写或改写SQL。

## 风险—机制—验证

| 风险 | 机制 | 实际结果 |
|---|---|---|
| 与既有环境互相影响 | 独立项目/卷/网络，仅loopback端口 | Compose静态校验PASS；运行中label项目=medslot-mq-a、网络medslot-mq-a_default、卷medslot-mq-a_mq_data；仅127.0.0.1:55672发布AMQP，无管理端口 |
| 凭证泄漏或意外重置 | ignored secret、不回显、CreateNew拒绝覆盖 | 静默加载、重复初始化拒绝且文件哈希不变PASS；stop/up后secret未改写，真实认证仍成功 |
| 配置错误 | 端口/密码格式校验；Compose config --quiet | 非法端口拒绝、配置校验PASS |
| broker下载/运行失败 | 不修改全局TLS/代理，停止受影响路径；负责人手动拉取 | 负责人pull/up退出0、healthy；A续验版本4.4.1、真实AMQP认证/回环PASS |
| 权限/真实连接/持久化 | 真实客户端、唯一临时队列、命名卷 | 真实AMQP认证、publish confirm、consume回环PASS；stop/up后复用卷并再次连接PASS |
| 业务事务/重复发布/未知确认 | C的Outbox领取、Confirm/mandatory与故障测试 | C1-S03的10项真实MQ测试仍待C显式执行，不据环境通过宣称发布/Exactly Once通过 |

复验入口见[部署说明](../../deploy/README.md)，实际证据见[验证记录](../验证记录/RabbitMQ公共接入验证.md)。
