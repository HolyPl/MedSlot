# 求解器原生兼容性入口

B3-S06由B维护源码/测试，A维护公共构建。仅OR-Tools JNI与最小CP-SAT兼容性冒烟，不是医疗调度实现，不批准ADR-004、不创建Worker。无domain/Server依赖，无Boot repackage。

2026-12-09 A直接读取Maven Central正式发布的ortools-java 9.15.6755 POM：protobuf-java 4.33.1、jna-platform 5.14.0，以及五个平台的9.15.6755 runtime原生包。子模块局部管理protobuf-java 4.33.1、jna-platform/jna 5.14.0，避免父Boot依赖管理覆盖OR-Tools要求；不改变Server/domain的依赖解析。保留官方跨平台runtime依赖，未自行裁剪。

在仓库根、Java21下由B执行：
```powershell
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-solver test
./backend/mvnw.cmd -B -ntp -f backend/pom.xml -pl medslot-solver dependency:tree '-Dincludes=com.google.ortools:*,com.google.protobuf:*,net.java.dev.jna:*'
```

A仅静态接入，未运行B的JNI测试，不声明运行成功。B须核对实际依赖树版本、Loader与原生可行/无解模型测试结果；失败不得skip或回落Mock。正式发布POM：https://repo.maven.apache.org/maven2/com/google/ortools/ortools-java/9.15.6755/ortools-java-9.15.6755.pom

B实际执行结果（2026-12-09）：Java21编译和依赖树PASS；Windows原生`CpSolver.solve`在msvcp140.dll中访问违规，测试进程退出1，0项完成。尚未通过兼容性验收，停止Windows原生重试，等待负责人检查宿主原生环境；不自动安装/升级运行库。直接全reactor测试也会触发该失败，不能用此前全量通过成绩覆盖。domain75项回归PASS且无OR-Tools依赖。详见[失败证据与复验步骤](../../docs/验证记录/B3-S06-OR-Tools兼容性与原生冒烟.md)。

2026-12-09 B3-S06最新协作反馈（B执行，A未代跑）：依赖树退出0，OR-Tools9.15.6755/Protobuf4.33.1/JNA5.14.0符合局部锁定；Java21.0.7编译成功，test退出1。首个contradictoryFiniteModelIsProvenInfeasible在CpSolver.solve原生崩溃，EXCEPTION_ACCESS_VIOLATION 0xc0000005，msvcp140.dll+0x12f58 → abseil_dll.dll+0x85335；B报告系统msvcp140版本14.50.35719.0，尚不能据此断定根因。0项完成，不算PASS。B3-S06保持在研/原生运行阻塞，依赖树正确不代表JNI兼容。停止Windows原生重试，不改宿主；当前不要直接运行含solver测试的全reactor verify，可按任务选择既有非solver模块。B另行整理中文验证记录和手动帮助要求，A后续据实际产物补链接，不编造故障恢复结果。未推进下一A业务。
