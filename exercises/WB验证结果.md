# WB 验证结果与修正记录

## 2026-10-22：修正并验证你的 WB 实现

本次直接修正项目根目录 `WB.scala`，保留你的 `fmem` 输入别名、
`active` 握手屏蔽和 `io.in.fire` 写回事件表达方式。
没有增加寄存器或额外流水拍；WB 仍然是组合模块。

### 修改内容

| 原有问题 | 当前处理 |
|---|---|
| MemoryPacket 直接连到结构不同的 CommitPacket | 逐字段组包，将 result 转成 wdata，保留 PC、指令、rd 和四种故障标记 |
| illegal 同时被当成写回资格、写回事件和退休条件 | 分成 canWrite 与 writeEvent，分别表示候选资格和本拍实际写回 |
| SW、BEQ、写 x0 被误判为故障或不退休 | retireValid 依据交付且无故障；trapValid 依据交付且有故障 |
| 不写回时地址与数据仍透传 | 按题目约定归零，旁路三字段直接跟随真实写口 |

你在本次修改前已经补齐了四种故障检查和组合握手，予以保留。
该握手保证 `in.fire == out.fire`，所以使用 `io.in.fire` 是正确的。
flush/reset 关闭交付，写口、旁路、退休及故障事件也随之关闭。

关键区别已写入源码注释：`CommitPacket.regWrite` 是不含 fire 的候选属性，
`rfWen` 才是实际写使能；无写使能时地址/数据归零是本题接口约定，
并非寄存器堆忽略写请求的唯一保障。

### 实际验证

| 检查 | 结果 |
|---|---|
| 当前 WB.scala + 原有 tests-wb | **11 项通过，0 失败** |
| 生成 SystemVerilog | 通过，输出 generated/wb/WB.sv |
| Verilator lint | 通过 |
| 其他现有模块、RegFile 练习及 WB 测试 | 未修改 |

原有测试已覆盖本次缺陷，包括气泡、x0、SW/BEQ 等非写回退休、
全部 15 种非零故障组合、普通与故障包暂停、连续交付、flush/reset，
以及 240 周期固定种子混合交付；没有更改或放宽测试。

本次验证仅限独立 WB 模块。`RegFile.scala` 仍是待完成的进阶练习，
完整寄存器堆连接、CPU 顶层、程序级测试和 Vivado 验证尚未执行。

在项目根目录复测：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test WB.scala tests-wb --server=false --test-framework org.scalatest.tools.Framework
scala-cli run WB.scala --server=false --main-class GenerateWB
verilator --lint-only --top-module WB generated/wb/WB.sv
```

修改前的最新草稿保存在
本机的 `.exercise-backup/WB.scala.before-fix-20261022-p0ma5fr4.reference`，
可以与当前 WB.scala 对比。

本次日志（相对于项目根目录）：

- `build/verification/wb-completed-tests-20261022.log`
- `build/verification/wb-completed-rtl-20261022.log`

## 2026-10-20：首次出题时的参考答案验证

以下保留首次出题的历史记录；其中占位和学生实现状态描述的是当时情况。

本次验证的是**题目接口、测试与折叠参考答案**。
项目根目录 `WB.scala`、`RegFile.scala` 有意保留 `???`，供你独立完成，
不表示学生实现已经通过测试。要求与答案见 [WB练习.md](WB练习.md)。

### 验证结果

| 检查 | 结果 |
|---|---|
| WB 参考实现 + tests-wb | 11 项通过，0 失败 |
| RegFile 参考实现 + tests-regfile | 8 项通过，0 失败 |
| 两个参考实现生成 SystemVerilog | 通过 |
| 两个参考 RTL 的 Verilator lint | 通过 |
| 学生 WB/RegFile 接口骨架 Scala 编译 | 通过；运行含 ??? 的模块仍会抛出 NotImplementedError |
| 文档答案与实际验收源码比较 | 两个模块均一致 |
| 测试与隔离运行副本比较 | 一致 |
| 原有 IFU、IDU、EXU、EXUBuffered、EXUFlowThrough、MEM、MEMFast | 源码未改动 |

WB 覆盖普通结果、气泡、无写回退休、x0、全部 15 种非零故障组合、
普通/故障包背压、连续相同与不同包、flush、reset，以及 240 周期固定种子混合交付。
随机测试同时核对写回序列、实际写口形成的软件寄存器结果和正常退休/故障计数。

RegFile 覆盖全部 32 个寄存器、写入保持、独立组合读口、x0、写禁用、
双口/单口同拍写优先旁路、复位与写入冲突，以及 128 周期软件模型对照。
测试明确区分时钟沿之前的旁路值和时钟沿之后的存储值。

本次没有实现 CPU 顶层、级间寄存器或冒险控制，也没有运行完整程序或 Vivado。
这里测试的是两个独立模块；后续仍需要 WB 与 RegFile 的实际硬件连接测试和 CPU 集成测试。
具体路线见 [五级流水线集成路线.md](五级流水线集成路线.md)。

### 学生实现的验收命令

在项目根目录运行，先完成 WB，再做 RegFile：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test WB.scala tests-wb --server=false --test-framework org.scalatest.tools.Framework
scala-cli test RegFile.scala tests-regfile --server=false --test-framework org.scalatest.tools.Framework
```

生成与检查各自 RTL：

```sh
scala-cli run WB.scala --server=false --main-class GenerateWB
verilator --lint-only --top-module WB generated/wb/WB.sv
scala-cli run RegFile.scala --server=false --main-class GenerateRegFile
verilator --lint-only --top-module RegFile generated/regfile/RegFile.sv
```

Scala 2 测试运行器回退、依赖可升级和多个 using directives 的提示与测试失败不同；
本次沿用现有依赖和工具版本，未为消除提示而升级。

### 参考实现的隔离与日志

参考源码放在 `build/verification/wb-reference/`，其中包含现有依赖源码和测试的副本。
它属于 Git 忽略的构建目录，不会替换根目录学生练习中的占位。
参考 RTL 位于该隔离目录内的 `generated/wb/` 和 `generated/regfile/`。

验证命令在隔离目录中执行：

```sh
scala-cli test WB.scala RegFile.scala tests-wb tests-regfile --server=false --test-framework org.scalatest.tools.Framework
```

以下日志路径相对于项目根目录：

- `build/verification/wb-reference-tests-20261020.log`
- `build/verification/wb-reference-rtl-20261020.log`
- `build/verification/regfile-reference-rtl-20261020.log`
- `build/verification/wb-student-compile-20261020.log`

原 WB 功能路线图已备份为
本机的 `.exercise-backup/WB.scala.before-exercise-20261020-pak9k04s.reference`。
