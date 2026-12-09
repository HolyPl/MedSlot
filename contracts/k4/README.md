# K4 草案可执行校验（C1-S01）

这是独立契约工具，不是 Python Agent 服务。基础来自 [K4 提案](../../docs/接口契约/K4-事务事件契约草案.md)，整体仍未冻结。正式业务由 Java 权威接口管理。

在仓库根目录运行，当前实测 Python 3.9.13 / jsonschema 4.16.0：

```powershell
python -B -m unittest discover -s contracts/k4/tests -v
python -B -m contracts.k4.validate docs/接口契约/合成示例/K4-预约取消事件草案.json --profile proposed-draft
```

本机已有依赖，本轮没有安装。其他环境缺少该项目库时可使用自己的隔离 Python 环境安装 `python -m pip install -r contracts/k4/requirements.txt`；这是配置指引，安装/干净环境复现本轮 NOT RUN，不修改主机全局配置。

- [Schema](../../docs/接口契约/结构定义/K4-事件信封草案.schema.json) 使用 Draft 2020-12；`base` 要求规格信封基础字段，版本1，非空ID、正整型业务版本、UTC时间、对象payload。
- `payloadVersion`、`causationType` 和 `payload.operationRef` 在 base 中可缺省，但出现时检查基础类型/值域；`proposed-draft` 显式要求这些候选字段。该模式只验证未批准草案，不能当正式版本协商协议。
- UTC采用本地自定义 `medslot-utc-instant-draft` FormatChecker：大写T/Z、可选任意位小数、实际日历有效；不支持闰秒。拒绝有偏移的非Z表示，不把输入自动改写。其他语言必须提供等价实现，单独载入Schema可能忽略自定义format。
- 校验是只读的；成功函数返回None，失败抛 `EnvelopeValidationError`；CLI成功退出0、非法JSON/结构或读失败退出1，未知参数由argparse返回2。输出不回显事件值。
- 基础模式允许未知eventType、额外字段和空payload，表示尚未校验事件注册、兼容策略及业务payload；正式消费者不得仅凭此结果执行副作用。traceparent只检查非空字符串，未验证W3C格式。ID格式/最大字节数、引用权限、事务/Inbox/去重、MQ/恢复均不在该工具中。

[技术验证记录](../../docs/验证记录/C1-S01-事件信封校验.md)与[验证记录](../../docs/验证记录/C1-S01-事件信封校验.md)记录真实结果和局限。没有接入 A 的根 Maven 或 Server。
