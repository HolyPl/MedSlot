# OR-Tools Java兼容性与原生冒烟

2026-12-09，Agent B。状态：构建与依赖检查PASS，Windows原生求解FAIL，B3-S06验收未通过。没有医疗数据、数据库操作或正式预约写入。

## 落点与版本

负责人要求先与A对齐。A创建`backend/medslot-solver/pom.xml`并在根pom注册；B提供`src/test/java/com/medslot/solver/OrToolsNativeSmokeTest.java`。该模块没有domain、Server、Spring依赖或Boot repackage。OR-Tools只在solver中声明，未污染纯domain。

[官方9.15发布](https://github.com/google/or-tools/releases/tag/v9.15)与[正式发布POM](https://repo.maven.apache.org/maven2/com/google/ortools/ortools-java/9.15.6755/ortools-java-9.15.6755.pom)作为版本依据；A核对发布POM后局部锁定Protobuf/JNA，避免父Boot依赖管理覆盖。实际dependency:tree解析：

|依赖|实际版本|
|---|---|
|ortools-java、win32-x86-64及其余四个平台runtime包|9.15.6755|
|protobuf-java|4.33.1|
|jna-platform、jna|5.14.0|

本机Java21.0.7、Maven Wrapper3.9.9、Windows 10 amd64。下载到其他平台包不等于测试其他平台。Linux/macOS/ARM/容器均NOT RUN。ADR-004仍PROPOSED。

## 机制与验收

测试读取JAR的pom.properties确认版本，然后调用真实`Loader.loadNativeLibraries()`。每个solver固定单搜索线程、seed30306、5秒求解参数；JUnit超时30秒只作测试保护，不承诺可抢占JNI或隔离崩溃。

|风险|机制/独立预期|实际结果|
|---|---|---|
|Java API不兼容/错误依赖覆盖|Java21编译、JAR版本断言、依赖树|PASS|
|原生求解不可用|Loader后实际调用CpSolver.solve|FAIL：JVM原生崩溃|
|只信可行状态|x∈[0,10]且x=7，读取值后直接断言7|NOT RUN，套件提前终止|
|将矛盾误报可行|x∈[0,1]且x=0、x=1，预期INFEASIBLE|进入此测试但solve崩溃，无求解结论|
|重复加载破坏后续求解|再次Loader后固定变量3并断言见证|NOT RUN|
|纯domain被原生依赖污染|domain回归与过滤依赖树|75项PASS、过滤结果为空|

无skip、Mock或换成纯Java求解器绕过。本次没有可行/无解状态输出，不能报告3项通过；Surefire显示0项完成并因fork异常退出构建失败。

## 命令与证据

仓库根PowerShell，设置仅当前进程的Java：

```powershell
$env:JAVA_HOME='C:/Program Files/Java/jdk-21'
$env:Path="$env:JAVA_HOME/bin;$env:Path"
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-solver test
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-solver dependency:tree '-Dincludes=com.google.ortools:*,com.google.protobuf:*,net.java.dev.jna:*'
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain test
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-domain dependency:tree '-Dincludes=com.google.ortools:*'
```

依次退出码1、0、0、0。domain为75项，0失败/错误/跳过。solver编译成功，19:42:16原生崩溃；依赖检查与domain测试未再次调用原生solver。

保留脱敏关键输出：

```text
ORTOOLS_SMOKE artifact=9.15.6755 java=21.0.7 os=Windows 10 arch=amd64
EXCEPTION_ACCESS_VIOLATION (0xc0000005)
C [msvcp140.dll+0x12f58]
C [abseil_dll.dll+0x85335]
mainJNI.SolveWrapper_solve -> SolveWrapper.solve -> CpSolver.solve
OrToolsNativeSmokeTest.contradictoryFiniteModelIsProvenInfeasible
Tests run: 0, Failures: 0, Errors: 0, Skipped: 0
The forked VM terminated without properly saying goodbye
Process Exit Code: 1
```

原始本地证据：`backend/medslot-solver/target/surefire-reports/2026-12-09T19-42-14_588-jvmRun1.dumpstream`与`backend/medslot-solver/hs_err_pid32672.log`。后者已被Git忽略；完整崩溃日志可能含进程环境，不入库/不发送。只摘录必要栈与版本。只读查询System32运行库文件版本为14.50.35719.0。Loader首次直接加载的126错误后有自身回退加载，最终已经进入solve；不能把中间126当成最终缺DLL结论。

## 阻塞与人工协助

已尝试：官方发布依赖局部锁定、真实测试一次、读原生栈、读运行库版本、依赖隔离和domain回归。未反复重试、换版本掩盖失败、修改PATH全局配置或安装运行库。目前无法从栈确定运行库/原生包/JDK哪一方根因。

请负责人在本机核对或由环境维护者检查Microsoft Visual C++ x64运行库健康状态及该原生崩溃；如需要修复/更新宿主组件，由负责人手动执行，不能据此假定“缺少运行库”。[OR-Tools Windows安装说明](https://developers.google.com/optimization/install/java/pkg_windows)列出Visual C++运行库前置。反馈实际检查/修复结果、运行库版本即可，不要发送完整环境日志或凭证。环境确认后复验上述solver test；如仍崩溃，仅反馈脱敏problematic frame/Java版本，再决定是否另做隔离平台定位。当前Windows路径停止。

## A合并清单与边界

1. A的根pom单行模块注册、solver子pom及模块README；B的真实JNI测试和本验证记录、Agent-B清单增量。共享目录已落盘，不需要复制另一套工程。
2. 聚合进度/需求追踪/研发日志/学习导航仅登记“兼容性准备已接入、原生求解失败待环境协助”，不能标F05或C3 VERIFIED。此前A全量测试成绩不包含新增solver。
3. 保留失败测试，不跳过来制造全量绿灯；当前直接全reactor test/verify会触发此阻塞。domain独立命令可正常运行。构建入口合并不等于B3-S06验收关闭。

该切片属于兼容性基础准备，按教学规范保留模块操作说明与真实验证，无业务表/SQL或业务模型可教学；后续CP-SAT业务适配须更新原有多检查教程，不能拿本例替代医疗调度实现。
