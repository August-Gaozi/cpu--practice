# EXU 验证记录

## 2026-10-14：缓存修正版与直通扩展

按你的要求修正 `EXUBuffered.scala` 的语法及状态逻辑，并新增独立的 `EXUFlowThrough.scala`，
实现空缓存时同拍直通。基础 `EXU.scala` 未改动。原稿和逐项解释见 [EXU缓存对比.md](EXU缓存对比.md)。

| 当前实现 | 测试 | RTL 生成 | Verilator lint |
|---|---|---|---|
| EXUBuffered：原题固定寄存器边界 | 8/8 通过 | 通过 | 通过 |
| EXUFlowThrough：空缓存直通 | 10/10 通过 | 通过 | 通过 |

原题测试检查接收后下一周期输出、保持完整旧包、上游无新输入时排空、同拍替换、缓存跳转、
禁止接受错误路径、flush/reset 和故障标记保存。
新增直通测试还检查已直通结果不重复保存、空缓存跳转不会阻止自身接收，以及固定种子下
48 条指令在输入空拍和下游暂停交错时的顺序、丢失与重复问题。

两个版本的延迟不同，分别使用以下命令：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test EXUBuffered.scala tests-exu-buffered --server=false --test-framework org.scalatest.tools.Framework
scala-cli test EXUFlowThrough.scala tests-exu-flow --server=false --test-framework org.scalatest.tools.Framework
```

本轮日志保存在 `build/verification/`：

- `exu-buffered-corrected-tests.log`、`exu-buffered-corrected-rtl.log`
- `exu-flow-tests.log`、`exu-flow-rtl.log`

生成文件分别在 `generated/exu-buffered/EXUBuffered.sv`、`generated/exu-flow/EXUFlowThrough.sv`。
这些是单模块功能和 RTL 检查，尚未进行整条 CPU 流水线或 FPGA 综合时序验证。
以下较早记录中的“缓存待完成”仅描述当时状态。

## 2026-10-12：重定向修正后的最新结果

本轮按你的要求直接修改了 `EXU.scala`。当前基础版 **14/14 项测试全部通过**，
SystemVerilog 生成及 Verilator lint 均通过。以下第一版失败记录仅作历史回顾。

本次读取的版本已修正 PC 透传并接好 out 数据和握手，但重定向仍是 `redirectValid := taken`。
这会在无有效输入、下游暂停、flush/reset 或故障时错误发出重定向。

主要改动：

1. `misaligned = !illegal && taken && (target(1, 0) =/= 0.U)`，未成立的 BEQ 不再误报。
2. 定义 `fault = illegal || misaligned`，有故障时使用默认零数据，关闭写回/访存控制，保留元数据与故障标记并继续交付。
3. 按本练习的额外保护约定，控制同时检查 op 能力和输入允许标记，寄存器写回再检查 rd 非零。
4. `redirectValid = out.fire && taken && !fault`，绑定实际交付；无重定向时 redirectPC 为 0。
5. 保留你的 switch 运算结构以及正确的 JALR 清 bit0 逻辑。

复测命令：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test EXU.scala tests-exu --server=false --test-framework org.scalatest.tools.Framework
scala-cli run EXU.scala --server=false --main-class GenerateEXU
verilator --lint-only --top-module EXU generated/exu/EXU.sv
```

本轮日志：`build/verification/exu-redirect-fixed-tests.log`、`build/verification/exu-redirect-fixed-rtl.log`。
修改前源码备份：`.exercise-backup/EXU.scala.before-redirect-fix-20261012`。
当前生成的 RTL 为 `generated/exu/EXU.sv`。这些本地生成目录与备份目录被 Git 忽略。

本轮验证的是基础 EXU；缓存实践 `EXUBuffered.scala` 仍待实现，未运行其测试。
模块仿真通过不代表整条流水线及 FPGA 时序已验证。

## 2026-10-12：你的第一版 EXU（历史检查）

当时检查第一版 `EXU.scala`，未修改你的实现。`EXUBuffered.scala` 尚未完成，不属于那次基础版检查范围。

运行基础测试的结果：**0/14 通过，14 项均在 RTL 生成阶段失败，尚未执行功能断言**。
共同阻断原因是 `io.in.ready`、`io.out.valid`、`io.out.bits` 各字段及两个 redirect 输出均未驱动，
firtool 报 `sink ... not fully initialized`。这不是 14 个独立的算法错误。

按本次读取的行号，检查发现：

| 位置 | 问题 | 影响与修正方向 |
|---|---|---|
| 第 80～85 行，模块结尾 | 内部 result 没接到输出，也缺握手、重定向连接 | 内部 Wire 不自动成为 io.out.bits；接好数据包、valid、ready，redirect 必须结合输出 fire、taken 和无故障 |
| 第 50 行 | `result.pc := fdecode.op` | ADD 的 PC 会变成操作编号 1，应透传 fdecode.pc |
| 第 84 行 | 目标未对齐判断缺 taken | BEQ 不成立时也会检查未使用的候选目标，应仅在合法且实际跳转时检查 |
| 第 53～55 行 | 写回与访存控制直接透传 | 需与当前 op 的能力、输入控制共同判断；寄存器写回还需 rd 非零 |
| 第 53～55、80～84 行 | 故障只设置标记，未屏蔽数据/控制 | illegal 或 targetMisaligned 成立时，应清零 result/memAddr/storeData，关闭三个副作用控制并禁止 redirect；故障包本身仍需交付 |

具体反例：

- ADD 输入 PC=`0x1000`、op=1，当前 result.pc 为 1。
- BEQ 的 src1=1、src2=2、PC=`0x1000`、imm=2，不会跳转，不能因为候选目标为 `0x1002` 而报对齐错误。
- JAL 的 PC=`0x1000`、imm=2，目标未对齐时不能继续写回链接结果 `0x1004`。
- 上游已标 illegal 的 SW，不能继续保留 memWrite=true。
- 本练习要求对控制进一步保护：ADD 即使误带 memWrite=true，也不允许写内存；rd=0 即使误带 regWrite=true，也不允许写寄存器。

建议先接好端口并修正 PC，再处理 `taken`、`fault` 与副作用控制。
完整参考答案仍在 `EXU练习.md` 的折叠区；你的运算主体无需因为缺失端口而全部重写。
原始测试日志：`build/verification/exu-first-review-tests.log`。

### 临时副本的进一步诊断

为越过输出未驱动的问题，在临时副本中仅添加数据输出、握手及重定向连接，保留你的 PC、
计算、控制透传和对齐判断原样，再运行相同测试：**7 项通过、7 项失败**。
这不是项目源码的测试结果，也不是完整修正版；目的是暴露被 RTL 生成错误遮挡的功能问题。

失败项涉及 PC 透传、BEQ 不成立时的对齐误报、异常时未关闭写回、x0 保护、非法包及操作能力控制。
其中名为“JALR 只清除目标 bit0”的用例，在目标计算部分能通过，失败发生于未对齐时仍允许写回；
不需要把你正确的 `Cat(sum(31, 1), 0.U(1.W))` 改掉。

临时副本添加的连接如下，项目源码未加入这些代码：

```scala
io.out.bits := result
io.out.valid := io.in.valid && !io.flush && !reset.asBool
io.in.ready := io.out.ready && !io.flush && !reset.asBool
io.redirectValid := io.out.fire && taken && !illegal && !result.targetMisaligned
io.redirectPC := Mux(io.redirectValid, target, 0.U)
```

日志：`build/verification/exu-first-review-wired-tests.log`。
检查前后 `EXU.scala` 的 SHA-256 一致，确认你的源码未被修改。

## 2026-09-20：出题参考答案验证（历史记录）

日期：2026-09-20。

验证对象是 `EXU练习.md` 折叠区中的参考答案，使用项目当时的 `DecodePacket` 和 `DecodeOp`。
参考实现放在临时目录，当时项目中的 `EXU.scala` 与 `EXUBuffered.scala` 保留待实现区域。
以下通过结果不表示你的练习已经完成；自行实现后应在项目目录重新测试。

| 检查 | 结果 |
|---|---|
| 基础 EXU 参考实现 | 14/14 项测试通过 |
| 单项缓存参考实现 | 8/8 项测试通过 |
| 基础 EXU SystemVerilog 生成 | 通过 |
| 基础 EXU Verilator lint | 通过 |

基础测试覆盖十条指令的数据路径、算术固定种子随机样例、32 位回绕、JAL/JALR 链接与目标、
BEQ 成立/不成立、目标未对齐、非法操作、x0 写回保护、控制标记、背压、flush、复位及连续指令。

缓存测试覆盖空时接收、满时等待、输出保持、同拍交付与替换、缓存后的跳转事件、
跳转交付时拒收年轻指令、flush/复位丢弃缓存、异常标记保存。

文档中的两份完整参考代码已与测试用源码逐字核对。
测试检查外部行为，不要求学习者采用参考答案的内部组织方式。

## 自己实现后的命令

```sh
source ~/Downloads/cpu-practice-tools/env.sh

# 基础功能
scala-cli test EXU.scala tests-exu --server=false --test-framework org.scalatest.tools.Framework

# 基础完成后，再验收缓存实践
scala-cli test EXUBuffered.scala tests-exu-buffered --server=false --test-framework org.scalatest.tools.Framework

# 基础 RTL
scala-cli run EXU.scala --server=false --main-class GenerateEXU
verilator --lint-only --top-module EXU generated/exu/EXU.sv
```

本次参考验证日志保存在本机忽略目录 `build/verification/`：

- `exu-reference-base.log`
- `exu-reference-buffered.log`
- `exu-reference-rtl.log`

这些是单模块仿真与 RTL 检查，不覆盖整条流水线、数据存储器、旁路网络、完整异常控制或 FPGA 时序。
