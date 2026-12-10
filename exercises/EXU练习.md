# EXU 执行级：按需求独立实现

这次不逐行填表达式。`EXU.scala` 只固定数据包、接口和生成入口，你需要把模块中的 `???`
替换成完整设计。自己决定怎样组织操作选择、公共加法、默认值、异常和握手。
先写出每种指令的数据流，再编码；不要求现在学习测试框架。

## 范围与前提

沿用现有 `DecodeOp` 的 10 条指令，不增加新指令或改动 IDU。`EXU.scala` 通过
`//> using file IDU.scala IFU.scala` 显式引入数据包与操作编号。
当前 Scala CLI 不递归处理 using file，所以必须把这些依赖直接列出；进阶文件同样列出全部依赖。
测试直接构造译码包，因此 IDU 的 WB 旁路实践可以继续独立完成。

基础 EXU 是组合模块，不含 ID/EX、EX/MEM 寄存器，不读写寄存器堆，也不真正访问数据内存。
输入的 `src1/src2` 已由 IDU/顶层准备好，x0、未使用源和数据相关由前级/顶层保证。
`imm` 已经是还原好的 32 位值，不要再扩展、移位或重新解析 `inst`。
`inst` 在这里仅作为诊断信息透传。

本阶段只实现教学子集，不包括完整 RV32I、数据旁路、load-use 检测或精确异常处理。
旧 EXU 功能路线图保存在 `.exercise-backup/EXU.scala.before-exercise`，以后再扩展其他 ALU 操作。

## 固定接口

`ExecuteIO` 中的方向均以 EXU 为参照：

| 端口 | 方向与含义 |
|---|---|
| `in` | 接收 `DecodePacket` 的 Decoupled 接口 |
| `out` | 发送 `ExecutePacket` 的 Decoupled 接口 |
| `flush` | 输入；更老指令/顶层要求取消当前工作 |
| `redirectValid` | 输出；本拍交付的指令要求 IFU 重定向 |
| `redirectPC` | 输出 UInt(32.W)；重定向目标，无重定向时为 0 |

`ExecutePacket` 已给出字段，你只需生成对应值：

| 字段 | 类型 | 契约 |
|---|---|---|
| `pc`, `inst` | UInt(32.W) | 原样透传输入 |
| `rd` | UInt(5.W) | 原样透传，即使不写回或指令异常 |
| `result` | UInt(32.W) | ALU 或链接地址结果；LW/SW/BEQ 为 0 |
| `memAddr` | UInt(32.W) | LW/SW 的有效字节地址；其他指令为 0 |
| `storeData` | UInt(32.W) | SW 的 src2；其他指令为 0 |
| `regWrite` | Bool | 该流水项后续是否允许写寄存器 |
| `memRead`, `memWrite` | Bool | 给后续 MEM 的访问控制信息 |
| `illegal` | Bool | 输入已标非法，或 op 不在支持范围内 |
| `targetMisaligned` | Bool | 合法且确实跳转，但最终目标未按 4 字节对齐 |

这些控制是流水项的属性，不是立即写入硬件的脉冲。MEM/WB 还必须结合流水项有效性及完成时机处理。
LW 的加载数据尚未返回，不能将 `memAddr` 当作写回值；后续 MEM 根据 `memRead` 选择真正的加载结果。

## 需求一：执行语义

所有加减只保留低 32 位；普通整数溢出不产生异常。以下 `pc` 指当前输入指令的 PC，
不是 IFU 此刻可能已经前进的 PC。操作编号来自已有 `DecodeOp`。

| 操作 | result | memAddr | storeData | 是否跳转 | 目标 |
|---|---|---|---|---|---|
| ADD | src1 + src2 | 0 | 0 | 否 | — |
| SUB | src1 - src2 | 0 | 0 | 否 | — |
| ADDI | src1 + imm | 0 | 0 | 否 | — |
| LW | 0 | src1 + imm | 0 | 否 | — |
| SW | 0 | src1 + imm | src2 | 否 | — |
| BEQ | 0 | 0 | 0 | src1 与 src2 相等时 | pc + imm |
| LUI | imm | 0 | 0 | 否 | — |
| AUIPC | pc + imm | 0 | 0 | 否 | — |
| JAL | pc + 4 | 0 | 0 | 是 | pc + imm |
| JALR | pc + 4 | 0 | 0 | 是 | (src1 + imm) 的 bit0 清零 |

用这些例子先手算：

- ADD：`0xffffffff + 1` 得到 `0x00000000`。
- SUB：`0 - 1` 得到 `0xffffffff`。
- SW：src1=`0x2000`、imm=`0xfffffffc`、src2=`0x55`，地址为 `0x1ffc`，存储数据为 `0x55`。
- JAL：pc=`0x1000`、imm=`0x10`，链接地址是 `0x1004`，目标是 `0x1010`，二者用途不同。
- JALR：src1=`0x2001`、imm=`4`，相加得到 `0x2005`，清 bit0 后目标为 `0x2004`。

LW/SW 地址暂不在 EXU 检查对齐，不得擅自清低位；此问题留给 MEM/异常处理。
`targetMisaligned` 只描述指令跳转目标，不描述数据地址。

## 需求二：控制信息与故障处理

在没有故障时，三个输出控制由“op 允许的功能”和输入控制共同决定：

- `regWrite`：ADD/SUB/ADDI/LW/LUI/AUIPC/JAL/JALR 才具有写回能力，且输入 regWrite 为真、rd 非零。
- `memRead`：只允许 LW，且输入 memRead 为真。
- `memWrite`：只允许 SW，且输入 memWrite 为真。

这使 EXU 不会强行打开上游关闭的控制，也不会让 ADD 因错误 memWrite 标记而写内存。
正常 IDU 会输出一致的控制，测试另包含部分错误控制输入来检查这些边界。
其他数据字段仍按执行表计算，例如 regWrite 为 false 的 JAL 仍产生链接候选值并跳转。

故障规则：

1. 输入 illegal 为真，或 op 为 INVALID/11～15：输出 illegal=true。
2. 仅对合法且实际要跳转的指令检查最终目标低两位。BEQ 不成立时不报目标对齐错误。
3. JALR 先清 bit0，再检查四字节对齐；不能顺手清 bit1。目标 `0x2003` 清 bit0 后是 `0x2002`，仍未对齐。
4. illegal 优先；非法包的 targetMisaligned 为 false。
5. 两种故障中的任一种成立：result、memAddr、storeData 全部置 0，三个写回/访存控制全 false，不发 redirect；pc/inst/rd 保留。
6. 故障包仍正常参与握手，不能通过抹掉 out.valid 将它吞掉。

这里只传递故障信息。完整 CPU 还需要由异常控制器接收它、冲刷年轻指令并选择异常入口。

## 需求三：握手与重定向

- 正常情况下，输入有效则输出有效；下游 ready 则上游 ready。无输入时不交付，但仍可以 ready。
- flush 或复位有效时，不接收、不交付、不发 redirect。
- 基础版没有缓存；下游暂停时，上游应保持有效的 DecodePacket，不能推进到下一条。
- 下游暂停不应抹去 out.valid；但本次跳转必须等待实际输出交付才能发 redirect。
- redirectValid 是“本拍交付了一条合法、目标对齐且实际跳转的指令”。它是组合事件信号，在完成握手的时钟沿被接收，不需要多打一拍。
- redirectPC 仅在 redirectValid 为真时给出目标，其余为 0。
- 不要加一个全局“已经跳转过”标志：连续两条跳转各交付一次，应能连续产生两个事件。

示例：同一条 JAL 等待下游两拍。

| 周期 | in.valid | out.ready | out.valid | in.ready | redirectValid |
|---|---:|---:|---:|---:|---:|
| N | 1 | 0 | 1 | 0 | 0 |
| N+1 | 1 | 0 | 1 | 0 | 0 |
| N+2 | 1 | 1 | 1 | 1 | 1 |
| N+3，上游已撤销 | 0 | 1 | 0 | 1 | 0 |

顶层以后把 redirect 送给 IFU 和更年轻的流水项；**不要把 EXU 自己的 redirectValid 直接接回自己的 flush**，
否则会形成“redirect 导致 flush，flush 又取消 redirect”的组合环，还会取消跳转自己的链接写回。
flush 输入在本题中代表来自更老指令/外部控制的取消。顶层下游 ready 也应避免通过当前 redirect 反馈形成组合环。

## 实现步骤由你安排

建议先在纸上划分“数据计算、故障判断、控制保护、握手事件”四部分，再写模块。
可以用 switch/is、when/elsewhen 或组合选择器；不强制模仿参考答案。
要求所有输出有驱动，没有隐含存储，也不要把 PC 计数器搬进 EXU。

## 基础验收

在项目根目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test EXU.scala tests-exu --server=false --test-framework org.scalatest.tools.Framework
```

14 项测试已写好，包括固定样例和固定种子的算术随机测试。实现前的 `???` 会在电路生成时失败，属于预期状态。
测试从公开接口判断行为，不限制你如何组织内部电路。补完后也可以生成 RTL：

```sh
scala-cli run EXU.scala --server=false --main-class GenerateEXU
verilator --lint-only --top-module EXU generated/exu/EXU.sv
```

EXU 测试使用独立目录，原 IFU 和 IDU 命令仍然可用。不要用 `scala-cli test .` 一次加载尚未完成的所有练习。

可能看到 Scala 2 测试运行器回退、ScalaTest 可升级、多文件 directives 或 chaining using file 的提示。
本题已经显式列出所需源码，链式引用被忽略不会漏掉这些依赖。它们与功能测试失败不同，
请看最终的 passed/failed 数量及具体异常；不用为了消除提示改动当前 Scala/Chisel 版本。

## 解释题

1. JAL 为什么需要同时计算 pc+4 和 pc+imm？分别送到哪里？
2. 为什么 SW 的 src2 不能被立即数替换？EXU 的地址计算和存储数据有什么区别？
3. imm 用 UInt 存着 `0xfffffffc` 时，为什么与地址相加仍能表示减 4？
4. 为什么 BEQ 不成立时，无须检查候选跳转目标对齐？JALR 清 bit0 是否足够？
5. 为什么等待下游时 out.valid 可以为真，但 redirectValid 必须为假？
6. 为什么不能只靠 regWrite 判断是否执行 JAL 或 LW？
7. 如果上游在每次 fire 后仍持续提供同一个有效包，EXU 能否自己判断这是同一条指令重发？
8. 自己的 redirect 接回自己的 flush 会有什么问题？哪些较年轻的流水项应该被冲刷？

## 进阶实践：单项结果缓存

基础版通过后，实现独立文件 `EXUBuffered.scala`，保留基础 EXU。
可实例化基础 EXU 作为组合计算单元，也可以复用你自行拆出的逻辑。
端口仍为 ExecuteIO，但现在允许先接收指令，把结果保存到内部寄存器，等下游就绪后再交付。
这不是更大容量队列：缓存最多保存一条结果。

要求：

1. 空缓存时，即使下游暂停也可接收一条；输入在时钟沿被接收后，下一周期输出才有效，不能同拍直通。
2. 满且下游暂停时，不接收下一条；完整输出包与关联跳转信息必须保持，不受输入变化影响。
3. 缓存中的普通指令交付时，可以同拍接收下一条替换；连续正常输入下填满后每拍交付一条。
4. 跳转在进入缓存时不对外重定向；只有缓存中的跳转实际交付时，才对外发 redirect，并同时保留链接写回。
5. 旧跳转交付的当拍，禁止同时接收下一条。此时输入可能是错误路径，即使缓存即将空出也不能收下。
6. 外部 flush 当拍屏蔽接收、交付和 redirect；在采样 flush 的时钟沿清空缓存。复位也清空，解除后旧结果不能复活。
7. 非法/目标未对齐标记必须与结果一起缓存；它们不产生普通跳转事件。
8. redirectPC 无效时仍为 0；结果缓存的空闲 bits 不作要求。

普通替换时序：

| 周期开始状态 | 下游 ready | 上游指令 | 本拍输出 | in.ready | 时钟沿之后 |
|---|---:|---|---|---:|---|
| 空 | 0 | A | 无 | 1 | 保存 A |
| A | 0 | B | A，有效但未交付 | 0 | 仍为 A |
| A（普通指令） | 1 | B | A，完成交付 | 1 | 保存 B |
| JAL | 1 | 错误路径 C | JAL，交付并 redirect | 0 | 空，C 不接收 |

顶层仍须根据 redirect 清掉缓存上游的错误路径，并提供目标路径指令；缓存自己不能替顶层撤销上游指令。
故障提交与精确异常的全流水线控制仍由以后顶层实现，当前实践不构成完整异常处理。
此缓存已经承担一个流水寄存器边界，将来接顶层时应决定它是否替代 EX/MEM，避免无意增加一级。

进阶测试命令（基础实现也必须已完成）：

```sh
scala-cli test EXUBuffered.scala tests-exu-buffered --server=false --test-framework org.scalatest.tools.Framework
```

8 项测试检查空/满、背压稳定、连续替换、延迟重定向、错误路径拒收、flush、复位及故障信息保存。
这些是独立时序测试，不能拿基础版的“同拍输出”预期直接测试带缓存的版本。

2026-10-14 的修正版与直通扩展见 [EXU缓存对比.md](EXU缓存对比.md)：保留你的原稿，
逐项解释语法、空满状态和交付事件的修改。`EXUBuffered` 继续遵守以上原题时序；
新增 `EXUFlowThrough` 支持空缓存同拍直通，使用独立的 `tests-exu-flow` 验收。

## 参考答案

<details>
<summary>基础 EXU 完整参考实现（完成后再展开）</summary>

保留现有配置、导入、ExecutePacket、ExecuteIO 和生成入口，只替换 EXU 类。
这一种实现将计算和控制分开，不要求你使用同样的局部变量或选择结构。

```scala
class EXU extends Module {
  val io = IO(new ExecuteIO)
  val p = io.in.bits
  val result = WireDefault(0.U.asTypeOf(new ExecutePacket))
  result.pc := p.pc
  result.inst := p.inst
  result.rd := p.rd

  val supported = p.op >= DecodeOp.ADD && p.op <= DecodeOp.JALR
  val illegal = p.illegal || !supported
  val taken = WireDefault(false.B)
  val target = WireDefault(0.U(32.W))
  val candidate = WireDefault(0.U(32.W))
  val addr = WireDefault(0.U(32.W))
  val writes = WireDefault(false.B)

  switch(p.op) {
    is(DecodeOp.ADD) { candidate := p.src1 + p.src2; writes := true.B }
    is(DecodeOp.SUB) { candidate := p.src1 - p.src2; writes := true.B }
    is(DecodeOp.ADDI) { candidate := p.src1 + p.imm; writes := true.B }
    is(DecodeOp.LW) { addr := p.src1 + p.imm; writes := true.B }
    is(DecodeOp.SW) { addr := p.src1 + p.imm }
    is(DecodeOp.BEQ) { taken := p.src1 === p.src2; target := p.pc + p.imm }
    is(DecodeOp.LUI) { candidate := p.imm; writes := true.B }
    is(DecodeOp.AUIPC) { candidate := p.pc + p.imm; writes := true.B }
    is(DecodeOp.JAL) { candidate := p.pc + 4.U; writes := true.B; taken := true.B; target := p.pc + p.imm }
    is(DecodeOp.JALR) {
      candidate := p.pc + 4.U
      writes := true.B
      taken := true.B
      val sum = Wire(UInt(32.W))
      sum := p.src1 + p.imm
      target := Cat(sum(31, 1), 0.U(1.W))
    }
  }
  val misaligned = !illegal && taken && target(1, 0) =/= 0.U
  val fault = illegal || misaligned
  result.illegal := illegal
  result.targetMisaligned := misaligned
  when(!fault) {
    result.result := candidate
    result.memAddr := addr
    result.storeData := Mux(p.op === DecodeOp.SW, p.src2, 0.U)
    result.regWrite := writes && p.regWrite && p.rd =/= 0.U
    result.memRead := (p.op === DecodeOp.LW) && p.memRead
    result.memWrite := (p.op === DecodeOp.SW) && p.memWrite
  }
  io.out.bits := result
  io.out.valid := io.in.valid && !io.flush && !reset.asBool
  io.in.ready := io.out.ready && !io.flush && !reset.asBool
  io.redirectValid := io.out.fire && taken && !fault
  io.redirectPC := Mux(io.redirectValid, target, 0.U)
}
```

</details>

<details>
<summary>解释题参考回答</summary>

1. pc+4 是返回地址，放 result 供后续写 rd；pc+imm 是目标，交付时通过 redirectPC 送取指控制。
2. SW 的基址与立即数用于算地址，src2 是写进那个地址的数据，两条数据路径应分开。
3. 32 位加法取模 2^32；`0xfffffffc` 与 -4 的补码位模式相同，截断后得到正确地址。符号比较、算术右移则需要额外注意有符号性。
4. 不成立的分支不会使用候选目标；JALR 清 bit0 后 bit1 仍可能为 1，所以仍需检查四字节对齐。
5. valid 表示有结果，fire 表示对方接收；等待时不断 redirect 会重复触发前端冲刷，甚至取消还没交付的跳转。
6. x0 不更新寄存器，但 JAL 仍跳转、LW 仍访存。EXU 的 LW result=0 是占位，后续必须使用加载结果。
7. 不能；每次 valid&&ready 都表示一次新的交付。上游负责在交付后推进或撤销，不能按 PC/指令位相同去重。
8. 组合反馈可能使信号无法稳定，也会屏蔽跳转自身。顶层应冲刷分支之后的年轻指令，保留跳转及更老指令。

</details>

<details>
<summary>进阶实践完整参考实现：EXUBuffered</summary>

保留 EXUBuffered.scala 的导入与 using file，只替换 EXUBuffered 类。
这里把基础 EXU 当作组合计算单元。core 的 redirect 表示“跳转被内部缓存接收”，
我们把它保存为元数据，真正对外的 redirect 来自缓存输出的 fire，不能直接透传 core.redirectValid。

```scala
class EXUBuffered extends Module {
  val io = IO(new ExecuteIO)
  val core = Module(new EXU)
  val full = RegInit(false.B)
  val saved = RegInit(0.U.asTypeOf(new ExecutePacket))
  val savedRedirect = RegInit(false.B)
  val savedTarget = RegInit(0.U(32.W))

  io.out.bits := saved
  io.out.valid := full && !io.flush && !reset.asBool
  io.redirectValid := io.out.fire && savedRedirect
  io.redirectPC := Mux(io.redirectValid, savedTarget, 0.U)

  // 旧跳转交付时，输入端的指令可能属于错误路径，禁止同时接收。
  val room = (!full || io.out.ready) && !io.redirectValid
  core.io.in <> io.in
  core.io.flush := io.flush
  core.io.out.ready := room

  when(io.flush) {
    full := false.B
    savedRedirect := false.B
  }.otherwise {
    when(io.out.fire) {
      full := false.B
      savedRedirect := false.B
    }
    when(core.io.out.fire) {
      full := true.B
      saved := core.io.out.bits
      savedRedirect := core.io.redirectValid
      savedTarget := core.io.redirectPC
    }
  }
}
```

这里普通的“出队后入队”以入队更新优先，从而支持同拍替换；但旧跳转的输出事件会关闭 room，拒收年轻指令。
复位由 RegInit 控制，flush 清掉 full，因此不用在冲刷时清零整个数据寄存器也不会交付旧结果。

</details>

## 规范与练习约定

指令语义参考 [RISC-V RV32I 官方规范](https://docs.riscv.org/reference/isa/v20260120/unpriv/rv32.html)。
输出包布局、故障时的数据清零、控制保护、redirect 与交付绑定、缓存延迟和 flush 时序是本练习的实现约定。
需求不等同于完整 CPU 验证；验证记录见 [EXU验证结果.md](EXU验证结果.md)。
