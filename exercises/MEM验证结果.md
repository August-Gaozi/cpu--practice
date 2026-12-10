# MEM 验证结果与修正记录

## 2026-10-16：补全你的四状态实现

本次直接修改并验证项目根目录的 `MEM.scala`，保留你的四个状态、
`fexu` 输入寄存器、`Res` 响应寄存器和 `WBP` 组合组包方式。
代码中已添加中文注释，说明状态转换、握手和跨拍保存的原因。

### 修改内容

| 原有问题或未完成部分 | 当前处理方式 |
|---|---|
| 输入接收依赖外部内存是否就绪 | 空闲且没有 flush/reset 时即可接收；先保存输入，再独立等待请求握手 |
| 请求、输出数据只在部分条件下连接 | `io.req.bits`、`io.out.bits` 始终连接，由对应 valid 决定是否有效 |
| 接收新输入时可能用到上一条指令的寄存器值 | 当拍根据 `io.in.bits` 判断路径，同时将整包存入 `fexu` |
| 非访存与本地故障路径未完成 | 接收后直接进入结果状态，不发送内存请求 |
| LW、SW、普通结果与写回控制未完整区分 | LW 使用保存的响应数据，SW 输出零且不写寄存器，普通指令传递 EXU 结果；故障统一输出零并禁止写回，x0 禁止写回 |
| 旧响应可能影响下一条指令 | 接收新指令时清空 `Res`；仅在响应握手时保存新响应；仅有效访存结果使用响应错误标记 |
| 等待响应时的 flush 尚未完成 | 用 `killed` 记住取消；继续接收并丢弃旧响应，同拍 flush 与响应也丢弃 |
| reset 尚未完整处理 | 复位状态、保存的数据与取消标记；复位期间关闭四个通道的 ready/valid |

请求被接受后不会再次发送。响应被接受后保存在 `Res`，下游暂停时，
`fexu` 和 `Res` 均保持不变，因此由它们生成的 `WBP` 也保持不变。
这里无需再给 `WBP` 增加一级寄存器。

### 实际验证结果

| 检查 | 结果 |
|---|---|
| 当前 `MEM.scala` + `tests-mem` | **16 项通过，0 失败** |
| 当前实现生成 SystemVerilog | 通过，输出 `generated/mem/MEM.sv` |
| Verilator lint | 通过 |

保留原有 15 项测试，新增一项回归测试：一笔访存返回错误后，下一条本地故障指令
不能继承旧的响应错误或加载数据。该测试覆盖已有非法指令、跳转地址异常、
访存地址未对齐和读写控制冲突四种情况。
原有测试同时覆盖 LW/SW、非访存、请求与结果暂停、x0、各阶段 flush/reset、
取消后排空以及连续混合指令。

本次完成的是基础 MEM。进阶 `MEMFast.scala` 仍保留练习占位，未纳入本次测试。
尚未连接完整 CPU，也未进行 Vivado 综合或板级验证。
复位时外部内存也需要清除未完成事务；flush 无法撤销已经被内存接受的写操作。

### 复现命令与对比文件

在项目根目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test MEM.scala tests-mem --server=false --test-framework org.scalatest.tools.Framework
scala-cli run MEM.scala --server=false --main-class GenerateMEM
verilator --lint-only --top-module MEM generated/mem/MEM.sv
```

修改前的草稿保存在
本机的 `.exercise-backup/MEM.scala.before-completion-20261016-z4shgi4w.reference`，
可在编辑器中与当前 `MEM.scala` 对比。

本次日志路径（相对于项目根目录）：

- `build/verification/mem-completed-tests-20261016.log`
- `build/verification/mem-completed-rtl-20261016.log`

## 2026-10-14：首次出题时的参考答案验证

以下保留首次出题时的历史记录；其中“学生实现”与占位说明描述的是当时的状态。

本次验证的是**练习接口、测试和文档中的参考答案**，不是已经完成的学生实现。
项目根目录的 `MEM.scala`、`MEMFast.scala` 有意保留 `???`，供你独立完成。
可从 [MEM练习.md](MEM练习.md) 开始，折叠区同时给出了基础、进阶和解释题答案。

### 已执行的检查

| 检查 | 结果 |
|---|---|
| 基础参考 MEM + tests-mem | 15 项通过，0 失败 |
| 进阶参考 MEMFast + tests-mem-fast | 10 项通过，0 失败 |
| 基础参考生成 SystemVerilog + Verilator lint | 通过 |
| 进阶参考生成 SystemVerilog + Verilator lint | 通过 |
| 学生接口骨架 Scala 编译 | 通过；这不等于带 ??? 的模块可以生成电路 |
| 文档两个答案与用于验收的参考类比较 | 一致 |
| 其他现有模块源码核对 | IFU、IDU、EXU、EXUBuffered、EXUFlowThrough、WB 与本次开始前一致 |

基础仿真覆盖非访存透传、LW/SW、请求及结果保持、独立请求/响应握手、
三个非零地址低位、已有故障及控制冲突、读写响应错误、x0、关闭写回、
各阶段 flush/reset、取消后排空、同拍 flush 与响应，以及 18 条混合操作的连续执行。

进阶仿真覆盖请求与响应同拍握手、同拍成功/错误响应、24 笔固定种子的混合延迟事务、
请求未接受时不吞响应、请求与结果暂停、取消与排空、非访存、本地故障和四阶段复位。
测试检查公开端口，不依赖内部状态编码或变量名。

本次没有连接完整 CPU，也没有运行 Vivado 综合、时序分析或板级测试。
外部内存由测试驱动，结果不代表已经验证 RAM IP、Cache、AXI 或完整精确异常机制。

### 学生实现的验收命令

在项目根目录运行，先完成基础再做进阶：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test MEM.scala tests-mem --server=false --test-framework org.scalatest.tools.Framework
scala-cli test MEMFast.scala tests-mem-fast --server=false --test-framework org.scalatest.tools.Framework
```

保留 `???` 时生成模块会抛出 `NotImplementedError`，这是练习尚未完成的预期现象。
Scala 2 的测试运行器回退、多文件 directives 与依赖可升级提示不是测试失败；
本次验证沿用现有工具版本，没有升级项目依赖。

完成后生成 RTL：

```sh
scala-cli run MEM.scala --server=false --main-class GenerateMEM
verilator --lint-only --top-module MEM generated/mem/MEM.sv
scala-cli run MEMFast.scala --server=false --main-class GenerateMEMFast
verilator --lint-only --top-module MEMFast generated/mem-fast/MEMFast.sv
```

### 参考验收的隔离方式与日志

为保留你的练习区，用于本次运行的完整参考源码存放在
`build/verification/mem-reference/`，包含当前 IFU/IDU/EXU 的副本与两个文档答案。
测试使用项目中的同一份 `tests-mem`、`tests-mem-fast`；没有用另一套宽松测试。
该目录在 Git 忽略规则内，不会成为学生命令的默认源码。

以下路径均相对于项目根目录：

- `build/verification/mem-reference-tests.log`
- `build/verification/mem-fast-reference-tests.log`
- `build/verification/mem-reference-rtl.log`
- `build/verification/mem-fast-reference-rtl.log`
- `build/verification/mem-student-compile.log`

本次参考 RTL 位于 `build/verification/mem-reference/generated/`，
与今后由你自己生成的项目根目录 `generated/mem/`、`generated/mem-fast/` 分开。
原 MEM 路线图备份在 `.exercise-backup/MEM.scala.before-exercise`。
