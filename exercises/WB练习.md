# WB 写回级：按需求独立实现

最初采用 MEM/EXU 的需求题形式：只给出数据类型、端口和生成入口，
要求将 `WB.scala` 中的 `???` 替换为完整逻辑，不逐行填表达式。
本次测试已经提供；参考答案放在文末折叠区，建议先完成基础，再做独立的 RegFile 实践。

2026-10-22：已基于你的草稿修正基础 WB，11 项测试和 RTL 检查全部通过。
下面保留原始需求供你对照；RegFile 仍是待完成的进阶练习。
修改记录与原稿备份入口见 [WB验证结果.md](WB验证结果.md)。

## 本次范围

当前 MEM 已把 ALU 结果、JAL/JALR 的 PC+4 和 LW 加载值合并成
`MemoryPacket.result`。WB **直接使用它**，不重新解析 inst，也不再计算 load 地址或选择来源。
WB 不访问 RAM、不存放 32 个通用寄存器；它决定当前指令何时可以更新寄存器堆，并报告完成事件。

基础 WB 是组合模块，内部不缓存输入，不需要状态机。
真正保存 x0～x31 的是进阶题 `RegFile.scala`，将来由顶层连接。
MEM/WB 流水寄存器也由顶层安排，不能把组合 WB 当作隐含了一拍的寄存器。

这里的正常“退休”指一条指令完成；故障上报是另一类事件。
完整 CSR、异常入口跳转、精确异常和 store 提交管理不在本题范围内。

## 固定接口

`WritebackIO` 的方向以 WB 为参照：

| 端口 | 作用 |
|---|---|
| in | 接收 MemoryPacket，Flipped Decoupled |
| out | 向测试/提交观察端交付 CommitPacket，Decoupled |
| flush | 外部取消当前尚未提交的流水项 |
| rfWen / rfWaddr / rfWdata | 给寄存器堆的真实写使能、5 位写地址、32 位写数据 |
| wbValid / wbRd / wbData | 给现有 IDU 的 WB 旁路，与真实写口一致 |
| retireValid | 本拍成功交付了一条无故障指令 |
| trapValid | 本拍交付了一个故障包 |

WB 已经是最后一级，`out` 是完成/故障事件接口，不表示还有一个执行级。
为练习背压，接收端可以让 `out.ready=false` 暂停提交。
最初顶层可令它恒真，并旁观采样事件；将来若需要无阻塞日志，需另设日志缓存策略。

`CommitPacket` 字段约定：

| 字段 | 行为 |
|---|---|
| pc / inst / rd | 原样保留输入，即使不写回或有故障 |
| illegal / targetMisaligned / addrMisaligned / accessFault | 四个故障标记原样保留，不重新编码或选优先级 |
| regWrite | 该包具备写回资格：输入 regWrite=true、rd 非零、没有任何故障 |
| wdata | 具备写回资格时为输入 result，否则为 0 |

`out.bits.regWrite` 是**候选包的属性**，暂停时仍可以为真。
`rfWen` 是**实际写入事件的使能**，暂停时必须为假。
本题要求 out.bits 每拍按输入组装候选内容，不随 ready/valid 改变组包规则；
即使输入无效，也不能把这些数据位当作有效事件。

## W01：先画出三类事件

任何一个故障位为真，都视为有故障。定义事件时分清：

| 本拍已交付的包 | retireValid | trapValid | rfWen |
|---|---:|---:|---:|
| 正常 ADD/LW/JAL 等，允许写非 x0 | 1 | 0 | 1 |
| 正常 SW/BEQ，或关闭写回 | 1 | 0 | 0 |
| 正常指令，目标是 x0 | 1 | 0 | 0 |
| 任意故障 | 0 | 1 | 0 |
| 没有完成交付 | 0 | 0 | 0 |

不能拿 rfWen 统计指令完成数量：SW、BEQ、写 x0 的指令也会正常完成。
故障包不能被静默丢弃，更不能因为 out.valid=false 而永远卡住或从观察记录中消失。

## W02：握手与暂停

1. 正常运行时，输入有效则输出有效；下游 ready 则上游 ready。空输入时也可以 ready。
2. 输入与输出是同一拍的交付，`in.fire` 与 `out.fire` 应一致。
3. out.ready=false 时，out.valid 不应因此变低，但所有实际副作用和事件信号必须为假。
4. 模块无缓存：上游负责保持暂停中的有效包；每次交付后才可提供下一条。
5. 连续每拍都能交付；相同 PC/inst/data 连续交付也算多条，不能按值去重。
6. 所有组合输出必须始终有驱动。不要只在 when(fire) 中才连接 bits。

下面是一条写 x5=9 的正常指令等待两拍的时序：

| 周期 | in.valid | out.ready | out.valid | out.bits.regWrite | rfWen | retireValid |
|---|---:|---:|---:|---:|---:|---:|
| N | 1 | 0 | 1 | 1 | 0 | 0 |
| N+1 | 1 | 0 | 1 | 1 | 0 | 0 |
| N+2 | 1 | 1 | 1 | 1 | 1 | 1 |
| N+3，上游撤销 | 0 | 1 | 0 | 无效包，不使用 | 0 | 0 |

N+2 的写口信号在时钟沿被寄存器堆采样；不要再打一拍 rfWen，造成指令和写数据错位。

## W03：真实写口与 x0 保护

只有实际交付、没有故障、输入允许写回且 rd 非零，才令 rfWen 为真。
此时 rfWaddr=输入 rd，rfWdata=输入 result。
其余情况**写地址与写数据也输出 0**，便于观察与测试。

即使 MEM 已检查过 x0 和故障，WB 作为产生真实写副作用的位置仍要保护。
测试会故意送入 `regWrite=true` 的故障包或 rd=0 包，不能直接透传输入控制。

## W04：连接现有 WB → ID 旁路

wbValid、wbRd、wbData 分别与 rfWen、rfWaddr、rfWdata 一致。
WB 不知道 ID 当前在读哪个源寄存器，**不在这里比较 rs1/rs2**。
现有 IDU 使用 wbValid，再自行比较 wbRd 与源编号，选择新数据。

这条旁路解决“写回当拍读旧值”的问题；尚未到 WB 的相关指令仍需要顶层暂停或其他旁路。
不允许把一个还在等提交、没有真实写回的候选包当作本题的 WB 旁路事件。

## W05：flush 与 reset

flush 或 reset 有效当拍：

- in.ready=false、out.valid=false；
- rfWen、wbValid、retireValid、trapValid 全部为 false；
- rfWaddr、rfWdata、wbRd、wbData 全部为 0。

基础 WB 无内部存储，所以没有需要清掉的 pending 状态。
flush 后上游的 MEM/WB 寄存器必须撤销被取消项；
如果上游后来又给出一个 valid 包，WB 会把它当作新输入，不能自行识别“之前取消过”。

普通 EXU 分支发生时，WB 中的指令更老，不应被冲刷。
也不要将 WB.trapValid 组合接回自己的 flush，否则 flush 会取消产生 trap 的交付。
完整异常控制和年龄判断留到顶层，不能只靠这一个端口解决。

## W06：自行组织实现并验收

自己划分候选包组装、故障汇总、握手、真实写口、完成事件和旁路连接。
可使用 WireDefault、Mux、when，但不要求变量名与参考答案相同，也不要求内部使用 Reg。

在项目根目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test WB.scala tests-wb --server=false --test-framework org.scalatest.tools.Framework
scala-cli run WB.scala --server=false --main-class GenerateWB
verilator --lint-only --top-module WB generated/wb/WB.sv
```

已提供 11 项 WB 测试，覆盖候选包、真实写口、故障组合、暂停、冲刷、复位和连续交付。
学生文件仍有 `???` 时，生成电路会报 NotImplementedError，这是待实现占位。
Scala 2 测试运行器回退、依赖升级提示和多文件 directives 警告不等于功能测试失败；
本题显式列出全部源文件依赖，使用现有工具版本即可。不要用 `scala-cli test .` 加载未完成的其他练习。

## 解释题

1. 为什么 WB 没有 ALU/load/PC+4 选择器，也不需要 memRead？
2. 为什么 out.bits.regWrite=true 时，rfWen 仍然可能为 false？
3. 一条 SW 正常交付，三个事件信号分别是什么？
4. 为什么 WB 的 wbValid 不需要比较当前 IDU 的 rs1/rs2？
5. 连续三拍 in.valid=out.ready=true 且 bits 完全相同，会交付几次？为什么不能去重？
6. 故障包应不应该让 out.valid 为真？它应该算正常退休吗？
7. 为什么分支 flush 不应把通用寄存器堆清零？
8. 仅在 WB 屏蔽写口，能撤销已经在 MEM 发出的 SW 吗？

## 进阶实践：自己实现 CPU 的通用寄存器堆

在 `RegFile.scala` 中依次写 `Reg32` 和 `RegFile`。`GateDFF` 已通过 Scala CLI 的 `using file` 引入，沿用你接好的主从锁存器和 NOR 门。[GateDFF 源码](dff/GateDFF.scala)

1. 先写一个字。创建独立的 32 个 `GateDFF`，每次实例化写成 `Module(new GateDFF)`。它们共享字写使能，每个单元只接收对应的一位输入。检查输入第 1 位为 1 时，沿后也是输出第 1 位为 1。
2. 再写寄存器堆。x1～x31 各占一个 `Reg32`，两路读口都能读同一批字。把字的编号直接对应到 x 编号，给 x0 预留常量零的位置。两个读口各自判断是否命中本拍写入。

固定接口：rs1Addr、rs2Addr 为 5 位输入；rs1Data、rs2Data 为 32 位输出；
wen 为输入 Bool，waddr 为 5 位输入，wdata 为 32 位输入。

要求：

1. 保存 32 个 32 位寄存器；为方便学习测试，复位后全部为 0。
   全寄存器清零是本练习的约定，不是软件可以普遍依赖的 RISC-V 启动保证。
2. 两个读口为组合读，改变地址后不需要等时钟就能读到对应值。
3. 一个写口：wen=true 且 waddr 非零时，在时钟沿保存 wdata。
4. x0 恒为零；任何写 x0 的尝试都无效，也不能通过旁路让读 x0 返回非零。
5. 同拍读写相同非零编号时，读口在沿前立即返回 wdata；两个读口分别判断，可同时命中。
6. wen=false 时不写入、不旁路，读到存储中的旧值。
7. reset 当拍两读口输出 0；采样复位的时钟沿清空所有保存值，复位优先于写入和旁路。
8. 不添加 flush 输入。普通分支取消的是年轻指令，不是已经写入的架构寄存器状态。

手算一次读写：x3 已保存 2，读地址为 3，写地址为 3，写数据为 9。

| 时刻 | wen | 读口值 | x3 保存值 |
|---|---:|---:|---:|
| 写使能尚未开启 | 0 | 2 | 2 |
| 开启写使能，尚未到时钟沿 | 1 | 9，来自旁路 | 2 |
| 经过时钟沿，再关闭写使能 | 0 | 9，来自存储 | 9 |

将来顶层连接关系：

```scala
regFile.io.rs1Addr := idu.io.rs1Addr
regFile.io.rs2Addr := idu.io.rs2Addr
idu.io.rs1Data := regFile.io.rs1Data
idu.io.rs2Data := regFile.io.rs2Data
regFile.io.wen := wb.io.rfWen
regFile.io.waddr := wb.io.rfWaddr
regFile.io.wdata := wb.io.rfWdata
idu.io.wbValid := wb.io.wbValid
idu.io.wbRd := wb.io.wbRd
idu.io.wbData := wb.io.wbData
```

这是连接片段，不是完整顶层。RegFile 和 IDU 都提供 WB 同拍旁路时，功能上重复但结果一致；
本阶段保留现有 IDU 接口，后续优化可以统一旁路位置。

写 `Reg32` 前可以先运行 `bash exercises/dff/check.sh dff` 单独验证一位触发器。写完 `RegFile` 后，用下面的命令运行整堆的 8 项测试并生成 RTL。测试覆盖全部寄存器、x0、写禁用、两路旁路、复位及随机读写。

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test RegFile.scala tests-regfile --server=false --test-framework org.scalatest.tools.Framework
scala-cli run RegFile.scala --server=false --main-class GenerateRegFile
verilator --lint-only -Wno-UNOPTFLAT --top-module RegFile generated/regfile/RegFile.sv
```

## 参考答案

以下只替换对应文件的 class，保留原来的 import、接口和 Generate 入口。
这些是参考实现；当前基础 WB 已补全，RegFile 仍保留待实现区域。
验证记录见 [WB验证结果.md](WB验证结果.md)。

<details>
<summary>基础 WB 完整参考实现</summary>

```scala
class WB extends Module {
  val io = IO(new WritebackIO)

  val packet = io.in.bits
  val fault = packet.illegal || packet.targetMisaligned ||
    packet.addrMisaligned || packet.accessFault
  val active = !reset.asBool && !io.flush
  val canWrite = packet.regWrite && (packet.rd =/= 0.U) && !fault

  // 候选包描述这条指令；即使下游暂停，它仍可保持 valid 和写回资格。
  val event = WireDefault(0.U.asTypeOf(new CommitPacket))
  event.pc := packet.pc
  event.inst := packet.inst
  event.rd := packet.rd
  event.regWrite := canWrite
  event.wdata := Mux(canWrite, packet.result, 0.U)
  event.illegal := packet.illegal
  event.targetMisaligned := packet.targetMisaligned
  event.addrMisaligned := packet.addrMisaligned
  event.accessFault := packet.accessFault
  io.out.bits := event
  io.out.valid := io.in.valid && active
  io.in.ready := io.out.ready && active

  // 写寄存器与输出交付是同一拍的事件，不能将写使能再寄存一拍。
  val write = io.out.fire && canWrite
  io.rfWen := write
  io.rfWaddr := Mux(write, packet.rd, 0.U)
  io.rfWdata := Mux(write, packet.result, 0.U)
  io.wbValid := io.rfWen
  io.wbRd := io.rfWaddr
  io.wbData := io.rfWdata

  // SW、BEQ、写 x0 都可能正常完成；故障交付单独报告。
  io.retireValid := io.out.fire && !fault
  io.trapValid := io.out.fire && fault
}
```

</details>

<details>
<summary>行为对照：用 RegInit/Vec 描述相同的寄存器堆接口</summary>

```scala
class RegFile extends Module {
  val io = IO(new RegFileIO)

  val regs = RegInit(VecInit(Seq.fill(32)(0.U(32.W))))
  val write = io.wen && (io.waddr =/= 0.U) && !reset.asBool
  when(write) {
    regs(io.waddr) := io.wdata
  }

  // 同拍旁路是组合选择；寄存器本体仍在时钟沿才更新。
  def read(addr: UInt): UInt = {
    Mux(reset.asBool || (addr === 0.U), 0.U,
      Mux(write && (io.waddr === addr), io.wdata, regs(addr)))
  }
  io.rs1Data := read(io.rs1Addr)
  io.rs2Data := read(io.rs2Addr)
}
```

Seq.fill 在 Scala 展开时组织 32 个元素，Vec 表示可动态选择的硬件集合，
RegInit 让整个集合具备跨时钟保存能力。read 方法生成读口的组合选择电路；
调用两次产生两路读数据逻辑，不是在硬件运行时调用软件函数。

</details>

<details>
<summary>解释题参考答案</summary>

1. MEM 已将最终值统一为 result；WB 只控制是否、何时提交该值。
2. 候选资格与交付事件不同。下游暂停、输入无效、flush/reset 都不能产生真实写口。
3. retireValid=1、trapValid=0、rfWen=0。
4. WB 只报告实际写回；匹配当前源地址是 IDU/读口旁路的工作。
5. 三次。协议以每次 fire 定义一次交付，重复指令和循环都可能具有相同内容。
6. 应正常交付；发生交付时 trapValid=1、retireValid=0。
7. 寄存器堆保存已提交状态；分支冲刷应仅清掉错误路径上的未提交项。
8. 不能。store 已经发生的外部副作用无法靠 WB 屏蔽写寄存器撤销，
   需要后续从请求发出时机、指令年龄和异常控制共同保证。

</details>

完整 CPU 的后续模块、流水边界和集成验收顺序见 [五级流水线集成路线.md](五级流水线集成路线.md)。
