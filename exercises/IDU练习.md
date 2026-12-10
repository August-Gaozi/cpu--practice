# IDU 译码练习

目标：在已完成 IFU 的基础上，实现一个组合译码器。题目、测试和参考答案都已提供，先补全 `IDU.scala` 的 D01～D13，再做 WB 旁路实践。

## 本阶段做什么

支持 10 条 RV32I 指令：ADD、SUB、ADDI、LW、SW、BEQ、LUI、AUIPC、JAL、JALR。
这是教学子集，其他指令统一标记 `illegal=true`，不是完整 RV32I 实现。
这里只识别指令、生成立即数、选取寄存器操作数及控制信息，不执行加法/分支、不访问数据内存。
跳转目标、JAL/JALR 的链接值 PC+4 由后续 EXU 根据 `op` 计算。

输入 `FetchPacket` 沿用 IFU 中的定义，Scala CLI 通过文件顶部的 `//> using file IFU.scala` 加入该源码。
顶层最终会在 IFU 与 IDU 之间加入 IF/ID 寄存器，在 IDU 后加入 ID/EX 寄存器；目前只单独测试各级。

## 先掌握三个新写法

```scala
val field = inst(19, 15)                 // 硬件切片，包含两端
val joined = Cat(high, low)             // 高位在前，拼接为 UInt
val repeated = Fill(20, inst(31))       // 将符号位复制 20 次
```

`Mux(condition, whenTrue, whenFalse)` 创建组合选择逻辑。
`WireDefault(0.U.asTypeOf(new DecodePacket))` 创建组合连线并给每个字段默认零值，
后面的赋值再覆盖选中的字段。这能防止漏接输出，也避免上一条指令的控制信息被错误保留。

## 指令字段与立即数

| 字段 | 指令位段 | 位宽 |
|---|---|---:|
| opcode | inst[6:0] | 7 |
| rd | inst[11:7] | 5 |
| funct3 | inst[14:12] | 3 |
| rs1 | inst[19:15] | 5 |
| rs2 | inst[24:20] | 5 |
| funct7 | inst[31:25] | 7 |

表中的方括号是位段说明，写 Chisel 时要换成圆括号。
这些固定位置不意味着每条指令都真的使用 rs1、rs2、rd：例如 ADDI 的 rs2 位置属于立即数。

| 立即数格式 | 还原规则 |
|---|---|
| I | inst[31:20]，符号扩展到 32 位 |
| S | inst[31:25] 接 inst[11:7]，符号扩展到 32 位 |
| B | inst[31]、inst[7]、inst[30:25]、inst[11:8]、0，符号扩展到 32 位 |
| U | inst[31:12] 后补 12 个 0 |
| J | inst[31]、inst[19:12]、inst[20]、inst[30:21]、0，符号扩展到 32 位 |

B/J 的编码步长是 2 字节；译码器应保留正确偏移。基础 RV32I 最终跳转目标的 4 字节对齐检查属于执行/异常处理，不能在这里直接丢弃偏移 bit 1。

## 10 条指令的译码表

以下 opcode/funct3/funct7 用十六进制表示，`—` 表示该指令不对这个字段施加约束。
尤其不要用 funct7 限制 ADDI/LW/JALR：那些位属于立即数。

| 指令 | opcode | funct3 | funct7 | 内部 op | 立即数 | 使用 rs1 | 使用 rs2 | 写 rd | 读内存 | 写内存 |
|---|---|---|---|---:|---|---|---|---|---|---|
| ADD | 33 | 0 | 00 | 1 | 0 | 是 | 是 | 是 | 否 | 否 |
| SUB | 33 | 0 | 20 | 2 | 0 | 是 | 是 | 是 | 否 | 否 |
| ADDI | 13 | 0 | — | 3 | I | 是 | 否 | 是 | 否 | 否 |
| LW | 03 | 2 | — | 4 | I | 是 | 否 | 是 | 是 | 否 |
| SW | 23 | 2 | — | 5 | S | 是 | 是 | 否 | 否 | 是 |
| BEQ | 63 | 0 | — | 6 | B | 是 | 是 | 否 | 否 | 否 |
| LUI | 37 | — | — | 7 | U | 否 | 否 | 是 | 否 | 否 |
| AUIPC | 17 | — | — | 8 | U | 否 | 否 | 是 | 否 | 否 |
| JAL | 6f | — | — | 9 | J | 否 | 否 | 是 | 否 | 否 |
| JALR | 67 | 0 | — | 10 | I | 是 | 否 | 是 | 否 | 否 |

表中的“写 rd”还需要满足 `rd != 0` 才能使 `regWrite` 为真；LW 的 rd 为 0 时仍须令 `memRead=true`。
这些布尔值是本条指令的控制信息，不是立即执行写寄存器/写内存的脉冲；后级必须结合流水项 valid 和实际交付/完成时机处理。

## 接口与安全默认值

- `in`：消费 IF/ID 提供的 `FetchPacket`；`out`：向 ID/EX 提供 `DecodePacket`。
- `rs1Addr/rs2Addr`：输出指令对应的原始寄存器编号；外部寄存器堆通过 `rs1Data/rs2Data` 返回组合读数据。
- 输出保留原始 pc、inst、rs1、rs2、rd；是否使用寄存器由 `usesRs1/usesRs2/regWrite` 表示。
- `src1/src2` 是寄存器源数据，不是已经选完 PC/立即数的 ALU 输入。未使用或编号为 x0 时输出 0。
- 非法指令：`op=0`、`imm=0`、使用标记与访存/写回标记全部为 false；仍输出 `illegal=true` 的有效指令包，不能默默丢弃。
- 无输入时 `out.valid=false`；下游不接收时 `in.ready=false`。正常情况下，`in.ready` 不依赖 `in.valid`。
- `flush` 或复位有效时，`in.ready` 和 `out.valid` 均为 false；输出数据位不要求清零。
- IDU 本身不存指令；下游暂停期间，上游和外部寄存器读数据需符合接口约定，顶层负责冲刷已存入的流水项。

## 填空顺序

| 题号 | 内容 |
|---|---|
| D01 | Bundle 字段和位宽 |
| D02 | 输入、输出握手接口方向 |
| D03 | 指令字段切片 |
| D04～D08 | I/S/B/U/J 立即数 |
| D09 | 十条指令的完整编码判断 |
| D10 | 内部操作编号与立即数选择 |
| D11 | 源寄存器使用、写回与访存标记 |
| D12 | 读取操作数及 x0 保护 |
| D13 | 握手、复位与冲刷 |

`???` 是待实现占位符；填完前不能成功运行验收，这是预期状态。

## 测试命令

在项目根目录执行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test IDU.scala tests-idu --server=false --test-framework org.scalatest.tools.Framework
```

11 项基础测试覆盖固定机器码、各类立即数边界、非法编码、x0、背压、冲刷和连续换指令。
测试代码已准备好，不要求你现在编写测试。

完成 WB 旁路实践后，当前测试目录还包含 `IDUBypassSpec.test.scala` 的 10 项旁路测试，
同一命令会运行总计 21 项。基础测试已将新增的 wbValid/wbRd/wbData 默认初始化为 false/0/0。

出题验证（2026-09-10）：基础参考答案在临时目录中通过 11/11 项测试，并通过 RTL 生成及
Verilator 检查；WB 旁路参考答案另通过全部基础测试和 4 项旁路测试（15/15）。
这是对题目和答案的验证，项目中的 `IDU.scala` 仍保留填空，需要你补全后运行上面的命令。

生成 RTL：

```sh
scala-cli run IDU.scala --server=false --main-class GenerateIDU
verilator --lint-only --top-module IDU generated/idu/IDU.sv
```

原 IFU 的测试命令保持可用：

```sh
scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
```

## 解释题

1. 为什么两个指令 opcode 相同，还需要检查 funct3/funct7？为什么不能对所有指令都检查 funct7？
2. `Cat` 的参数顺序会怎样影响结果？为什么负立即数必须做符号扩展？
3. 为什么 ADDI 的 inst[24:20] 不能直接当作真正需要读取的 rs2？
4. 为什么 LW x0 仍要保留 memRead，而 regWrite 应为 false？
5. 为什么非法指令仍要有一次有效交付？如果只把 out.valid 拉低会怎样？
6. 为什么组合译码器通常不需要 PC 寄存器？连续输入 SW、ADD、非法编码时，哪些控制字段必须恢复默认值？

## 实践题：WB 到 ID 的同拍旁路

假设外部寄存器堆在 WB 写入当拍仍然返回旧数据。给 IDU 增加：

- `wbValid: Bool`：本拍有一笔有效寄存器写回，不只是指令完成标记。
- `wbRd: UInt(5.W)`：目标寄存器编号。
- `wbData: UInt(32.W)`：最新写回值。

要求：

1. 真正使用 rs1/rs2、编号非零，并与有效 wbRd 匹配时，选 wbData；否则保持基础版选择。
2. 两个源可以同时命中同一个目标，必须同时更新。
3. 写 x0 不产生旁路；未使用的源仍为 0，不能被立即数字段碰巧匹配而污染。
4. SW 的 src2 是将来写内存的数据，也要旁路；ADDI 只对 src1 旁路。
5. flush/复位、非法指令和握手规则仍然满足基础要求，不额外增加一拍。

例子：WB 本拍向 x3 写入 9，寄存器堆读出的 x3 仍为 2；IDU 正在译码 ADD x5,x3,x3。
最终 src1 和 src2 应当都为 9。试着画出每个读口的选择电路，再编码。
本题只覆盖 WB -> ID，不能解决来自 EX/MEM 的所有依赖或 load-use 冒险。

### wbValid 由谁产生

本题的 wbValid 表示“WB 本拍有一笔有效的寄存器写回”，由 WB/顶层提供，
不通过与 IDU 源寄存器比较来产生。它可接到寄存器堆实际写使能；判断因素包括 WB 流水项有效、
该条指令的 regWrite、非零 rd，以及数据就绪、未被取消且允许本拍写回等条件。
有暂停/提交握手时，也要符合 WB 的实际完成约定。

WB 中的 regWrite 是随那条较早指令流转来的控制，不是当前 IDU 正在生成的 decoded.regWrite。
当前 `WB.scala` 仍是功能说明，所以单模块测试直接设置这三个 WB 输入，后续再由顶层连接。

例如 WB 正在向 x3 写 9，不论 IDU 在读 x3 还是 x7，wbValid 都为 true。
IDU 读取 x3 时命中旁路；读取 x7 时不命中。编号比较产生的是 hit1/hit2。
比较的是寄存器编号（x3 的编号是 3），不是内存地址，也不是寄存器里存的数值。

暂停期间若 WB 完成写入，下一拍 wbValid 可以撤销，但寄存器堆此时应返回更新后的值。
IDU 是组合模块，不需要也不会替寄存器堆记住上一拍的 wbData。

## 参考答案

<details>
<summary>D01～D13 完整参考实现（先完成再展开）</summary>

保留文件顶部配置和导入，下面代码对应操作编号、数据包和 IDU 类。

```scala
object DecodeOp {
  val INVALID = 0.U(4.W)
  val ADD = 1.U(4.W)
  val SUB = 2.U(4.W)
  val ADDI = 3.U(4.W)
  val LW = 4.U(4.W)
  val SW = 5.U(4.W)
  val BEQ = 6.U(4.W)
  val LUI = 7.U(4.W)
  val AUIPC = 8.U(4.W)
  val JAL = 9.U(4.W)
  val JALR = 10.U(4.W)
}

class DecodePacket extends Bundle {
  // D01：补全指令数据与寄存器编号的类型；其他控制字段已给出。
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val rs1 = UInt(5.W)
  val rs2 = UInt(5.W)
  val rd = UInt(5.W)
  val src1 = UInt(32.W)
  val src2 = UInt(32.W)
  val imm = UInt(32.W)
  val op = UInt(4.W)
  val usesRs1 = Bool()
  val usesRs2 = Bool()
  val regWrite = Bool()
  val memRead = Bool()
  val memWrite = Bool()
  val illegal = Bool()
}

class IDU extends Module {
  val io = IO(new Bundle {
  // D02：定义输入/输出握手接口；从 IF/ID 接收指令，向 ID/EX 发送结果。
    val in = Flipped(Decoupled(new FetchPacket))
    val out = Decoupled(new DecodePacket)
    val flush = Input(Bool())
    val rs1Addr = Output(UInt(5.W))
    val rs2Addr = Output(UInt(5.W))
    val rs1Data = Input(UInt(32.W))
    val rs2Data = Input(UInt(32.W))
  })
  val inst = io.in.bits.inst
  // D03：拆出指令字段；具体位段见题目中的编码表。
  val opcode = inst(6, 0)
  val rd = inst(11, 7)
  val funct3 = inst(14, 12)
  val rs1 = inst(19, 15)
  val rs2 = inst(24, 20)
  val funct7 = inst(31, 25)
  // D04：I 型立即数：符号扩展到 32 位。
  val immI = Cat(Fill(20, inst(31)), inst(31, 20))
  // D05：S 型立即数：先拼接分散位段，再符号扩展。
  val immS = Cat(Fill(20, inst(31)), inst(31, 25), inst(11, 7))
  // D06：B 型立即数：注意 inst(7) 的位置和最低位补零。
  val immB = Cat(Fill(19, inst(31)), inst(31), inst(7), inst(30, 25), inst(11, 8), 0.U(1.W))
  // D07：U 型立即数：低 12 位补零。
  val immU = Cat(inst(31, 12), 0.U(12.W))
  // D08：J 型立即数：注意 inst(20) 的位置和最低位补零。
  val immJ = Cat(Fill(11, inst(31)), inst(31), inst(19, 12), inst(20), inst(30, 21), 0.U(1.W))
  // D09：准确识别这 10 条指令；不要把立即数高位错当成 funct7 约束。
  val isAdd = opcode === "h33".U && funct3 === 0.U && funct7 === 0.U
  val isSub = opcode === "h33".U && funct3 === 0.U && funct7 === "h20".U
  val isAddi = opcode === "h13".U && funct3 === 0.U
  val isLw = opcode === "h03".U && funct3 === 2.U
  val isSw = opcode === "h23".U && funct3 === 2.U
  val isBeq = opcode === "h63".U && funct3 === 0.U
  val isLui = opcode === "h37".U
  val isAuipc = opcode === "h17".U
  val isJal = opcode === "h6f".U
  val isJalr = opcode === "h67".U && funct3 === 0.U

  // WireDefault 给全部字段默认值，避免遗漏组合输出；后续赋值可覆盖默认值。
  val decoded = WireDefault(0.U.asTypeOf(new DecodePacket))
  val legal = isAdd || isSub || isAddi || isLw || isSw || isBeq || isLui || isAuipc || isJal || isJalr
  decoded.illegal := !legal
  decoded.pc := io.in.bits.pc
  decoded.inst := inst
  decoded.rs1 := rs1
  decoded.rs2 := rs2
  decoded.rd := rd
  io.rs1Addr := rs1
  io.rs2Addr := rs2
  // D10：为各指令选内部 op 和立即数；R 型及非法指令的 imm 保持 0。
  when(isAdd) { decoded.op := DecodeOp.ADD }
    .elsewhen(isSub) { decoded.op := DecodeOp.SUB }
    .elsewhen(isAddi) { decoded.op := DecodeOp.ADDI; decoded.imm := immI }
    .elsewhen(isLw) { decoded.op := DecodeOp.LW; decoded.imm := immI }
    .elsewhen(isSw) { decoded.op := DecodeOp.SW; decoded.imm := immS }
    .elsewhen(isBeq) { decoded.op := DecodeOp.BEQ; decoded.imm := immB }
    .elsewhen(isLui) { decoded.op := DecodeOp.LUI; decoded.imm := immU }
    .elsewhen(isAuipc) { decoded.op := DecodeOp.AUIPC; decoded.imm := immU }
    .elsewhen(isJal) { decoded.op := DecodeOp.JAL; decoded.imm := immJ }
    .elsewhen(isJalr) { decoded.op := DecodeOp.JALR; decoded.imm := immI }
  // D11：生成操作数使用和写回/访存控制。写 x0 时不写寄存器，但 load 仍需访存。
  decoded.usesRs1 := isAdd || isSub || isAddi || isLw || isSw || isBeq || isJalr
  decoded.usesRs2 := isAdd || isSub || isSw || isBeq
  decoded.regWrite := (isAdd || isSub || isAddi || isLw || isLui || isAuipc || isJal || isJalr) && rd =/= 0.U
  decoded.memRead := isLw
  decoded.memWrite := isSw
  // D12：未使用的源操作数以及 x0 都输出 0，其余选外部寄存器读数据。
  decoded.src1 := Mux(decoded.usesRs1 && rs1 =/= 0.U, io.rs1Data, 0.U)
  decoded.src2 := Mux(decoded.usesRs2 && rs2 =/= 0.U, io.rs2Data, 0.U)
  // D13：组合握手与冲刷；flush/复位时既不接收也不交付。非法指令仍要交给后级。
  io.out.bits := decoded
  io.out.valid := io.in.valid && !io.flush && !reset.asBool
  io.in.ready := io.out.ready && !io.flush && !reset.asBool
}
```

</details>

<details>
<summary>解释题参考回答</summary>

1. opcode 只确定大类，ADD/SUB 还通过 funct7 区分；I 型高位属于立即数，限制这些位会把负数或较大立即数误判为非法。
2. `Cat(a,b)` 把 a 放高位、b 放低位；符号扩展在新增高位复制符号位，保留补码数值，例如 12 位 -1 扩展为 32 位全 1。
3. 字段位置固定不等于语义相同，ADDI 的该段是立即数的一部分；usesRs2 防止制造不存在的寄存器依赖。
4. x0 丢弃写回，但加载仍可能触发访问错误或内存映射设备的副作用；不能因为 rd=0 就取消访问。
5. 后级需要看见非法指令及其 PC，才能按约定报错/陷入；默默抹去 valid 可能吞掉错误，或让上游一直无法完成交付。
6. PC 由输入指令包提供，IDU 只做组合变换；默认值防止遗漏控制输出。SW 的 memWrite 到 ADD 时须为 false，R 型 imm 为 0，非法指令的写回和访存全部关闭。

</details>

<details>
<summary>实践题参考实现：WB -> ID 旁路</summary>

在 io 内新增三个输入：

```scala
val wbValid = Input(Bool())
val wbRd = Input(UInt(5.W))
val wbData = Input(UInt(32.W))
```

将原来 D12 的两条 src 赋值替换为以下代码，其他逻辑保留：

```scala
val hit1 = io.wbValid && io.wbRd =/= 0.U && io.wbRd === rs1
val hit2 = io.wbValid && io.wbRd =/= 0.U && io.wbRd === rs2
val read1 = Mux(hit1, io.wbData, io.rs1Data)
val read2 = Mux(hit2, io.wbData, io.rs2Data)
decoded.src1 := Mux(decoded.usesRs1 && rs1 =/= 0.U, read1, 0.U)
decoded.src2 := Mux(decoded.usesRs2 && rs2 =/= 0.U, read2, 0.U)
```

新增输入后，基础测试 defaults 中将 wbValid 设为 false、wbRd/wbData 设为 0，继续验证原行为。
外层选择确保“没有使用”和 x0 优先于旁路；两个命中判断相互独立，所以可以同时旁路。

</details>

## 规范来源

指令编码、立即数和 x0 语义参考 [RISC-V RV32I 官方规范](https://docs.riscv.org/reference/isa/v20260120/unpriv/rv32.html)。
只支持这 10 条指令、未知编码输出 illegal、op 编号及 flush 行为是本练习的接口约定。
