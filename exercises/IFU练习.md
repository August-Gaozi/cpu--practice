# IFU 补全练习

目标：用自己的写法补全 `IFU.scala`，检验你能否区分 Scala 配置与硬件信号，
并正确处理取指、握手、复位和重定向。可以使用等价实现，不要求逐字还原范例。

## 第一阶段：10 组基础填空

在 `IFU.scala` 中搜索 `E01` 到 `E10`，逐组替换 `???`。
`???` 是 Scala 的未实现占位符，执行到它会抛出异常；它不是 Chisel 的未知信号。
有些空尚未填好时，编译器也可能因类型不明确而报错，这是练习的预期状态。
保留类名、端口名和生成入口，方便使用已有测试。

| 题号 | 考查内容 | 完成后应能解释 |
|---|---|---|
| E01 | 数据包字段类型 | Bundle 为什么不自动保存数据？ |
| E02 | 地址范围约束 | 为什么这里检查 Scala 数值？ |
| E03 | 地址对齐约束 | 为什么范围合法还不一定能取指？ |
| E04 | 模块端口 | 哪一侧发出地址，哪一侧返回指令？ |
| E05 | 下游握手接口 | 数据与握手信号分别位于哪里？ |
| E06 | PC 寄存器 | 硬件常量、组合线和寄存器有什么区别？ |
| E07 | 数据连接 | 为什么 PC 改变后 ROM 输出会随之改变？ |
| E08 | 输出有效控制 | 哪些情况下不能让下游接收当前指令？ |
| E09 | PC 更新 | 同时出现多种控制条件时，谁优先？ |
| E10 | 硬件断言 | 为什么这里不使用 require？ |

基础版接口约定：32 位字节地址、32 位 RV32I 指令、组合读 ROM。
`imemInst` 和 `imemValid` 只描述当前 `imemAddr`，没有历史请求或延迟响应。
`out` 后面的 IF/ID 寄存器由顶层负责，本题不要求加入缓存或同步读内存。

请让最终电路满足以下行为：

- 复位到配置入口，拒绝范围非法或未对齐的入口参数。
- 只有一条指令被下游真正接收后，才顺序前进 4 字节。
- 下游不能接收或当前地址的指令不可用时，不能跳过该地址。
- 复位、重定向期间不能交付当前指令；输出无效时，数据位不要求清零。
- 下游暂停、ROM 未就绪也不能丢失重定向；连续重定向采用最新目标。
- 复位优先于重定向；重定向优先于顺序前进。
- 对齐的 32 位最大地址前进后，按 32 位结果自然回绕。
- 对硬件跳转地址做对齐断言；本题不要求实现 CPU 异常入口。

## 验收方式

在项目目录中执行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
```

基础测试共 6 项：范围约束、对齐约束、顺序取指与复位、等待与恢复、重定向、自定义入口与回绕。
断言写法还应自行检查，测试通过不是完整 CPU 正确性的证明。

补全后生成 RTL，观察 PC 是否确实是寄存器、输入输出方向是否正确：

```sh
scala-cli run IFU.scala --server=false --main-class GenerateIFU
verilator --lint-only --top-module IFU generated/ifu/IFU.sv
```

补全前的 `generated/ifu/IFU.sv` 是旧范例的产物，不代表当前练习代码可用。
建议先关闭它，完成练习后重新生成，再比较自己的理解与生成结果。

## 第二阶段：先用自己的话回答

1. `val pc = ...` 中使用 Scala 的 `val`，为什么 PC 在电路运行时仍然可以变化？
2. 重定向到来但尚未经过时钟沿时，输出的 PC/指令属于哪个地址？为什么必须处理输出有效信号？
3. 下游连续 3 拍不能接收时，PC 和指令应该怎样变化？允许发生几次交付？
4. 如果把组合 ROM 换成一拍后返回数据的 RAM，当前 PC 和返回的指令是否还一定匹配？缺少什么状态？
5. 如果只在重定向时修改 PC，却没有清除顶层已经存入 IF/ID 的旧路径指令，会发生什么？

## 第三阶段：现场实践——增加暂停和单步取指

基础题完成后，再为 IFU 增加两个一位硬件输入：`halt` 和 `step`。
目标是让调试者暂停取指，并在暂停时请求交付一条指令。
这里的“单步”只表示 IFU 向下游交付一条指令，不表示整颗 CPU 已执行完一条指令。

功能要求：

1. `halt=false`：保持基础版行为，忽略 `step`，清除未完成的单步请求。
2. `halt=true` 且没有单步请求：不交付指令，保持当前 PC；重定向仍然有效。
3. `halt=true` 时，`step` 的一拍高电平请求交付一次指令。
   请求同拍若数据有效且下游可接收，应允许立即交付。
4. 若数据不可用或下游暂停，请求必须被记住；`step` 变回低电平后也不能丢失。
   等条件满足，只交付一次，然后继续暂停。
5. 最多保留一次未完成请求；未完成期间的新 `step` 与原请求合并，不额外排队。
   即使旧请求完成当拍又有 `step`，也只完成一次，不留下第二次请求。
   约定调用方发一拍脉冲，不需要实现按键消抖。
6. 重定向当拍禁止交付，更新目标 PC，并作废所有未完成或当拍到来的单步请求。
   跳转后若仍暂停，必须收到新的 `step` 才能交付目标指令。
7. 复位清除未完成请求，PC 回到入口；复位优先级最高。

先画出“无未完成请求 / 有未完成请求”的状态变化，再开始编码。
不要只验证没有等待的情况：一拍请求与多拍等待之间的配合是本题重点。

至少验证下面这组时序。表中始终 `halt=true`，无复位/跳转，初始 PC=P、无未完成请求；
交付发生在每行结束的时钟上升沿，表中的 PC 是该时钟沿更新后的值。

| 拍 | step | imemValid | out.ready | 本拍是否交付 | 时钟沿后的 PC |
|---|---|---|---|---|---|
| 0 | 0 | 1 | 1 | 否 | P |
| 1 | 1 | 0 | 1 | 否，请求需保留 | P |
| 2 | 0 | 1 | 0 | 否，继续等待 | P |
| 3 | 0 | 1 | 1 | 是，仅一次 | P+4 |
| 4 | 0 | 1 | 1 | 否 | P+4 |

另外验证：请求同拍立即完成、重复请求合并、等待中重定向、重定向与 step 同拍、
解除暂停、等待中复位。建议新建 `tests/IFUStepSpec.test.scala` 自己编写这些测试。
扩展接口后，在原基础测试的 `defaults` 中把 `halt`、`step` 都初始化为 false，
让原来的 6 项基础测试继续通过。

## 备份

原范例保存在 `.exercise-backup/IFU.scala.reference`，仅供完成后复盘或恢复。
它使用非 `.scala` 后缀，并被 Git 忽略，避免与练习类重复编译。
可以先完成基础填空，再展开下方参考答案，逐项检查自己的理由。

## 参考答案（建议完成后再展开）

以下是一种实现，等价且满足接口约定的写法也可以。
参考答案只放在本文中，`IFU.scala` 仍保留填空练习。

<details>
<summary>第一阶段：E01～E10 完整参考代码</summary>

这段代码对应 `FetchPacket` 和 `IFU` 两个类。
文件顶部的 Scala CLI 配置、导入和末尾的 `GenerateIFU` 沿用练习文件即可。

```scala
class FetchPacket extends Bundle {
  // E01：字段描述类型和位宽，不会自行创建寄存器。
  val pc: UInt = UInt(32.W)
  val inst: UInt = UInt(32.W)
}

class IFU(resetVector: BigInt = BigInt("80000000", 16)) extends Module {
  // E02、E03：生成电路时检查 Scala 参数，不产生硬件比较器。
  require(resetVector >= 0 && resetVector < (BigInt(1) << 32),
    "入口必须是 32 位地址")
  require((resetVector & 3) == 0, "RV32I 入口必须按 4 字节对齐")

  val io = IO(new Bundle {
    // E04：方向以 IFU 为参照。
    val imemAddr: UInt = Output(UInt(32.W))
    val imemInst: UInt = Input(UInt(32.W))
    val imemValid: Bool = Input(Bool())
    val redirectValid: Bool = Input(Bool())
    val redirectPC: UInt = Input(UInt(32.W))

    // E05：IFU 是生产方，输出 bits/valid，接收 ready。
    val out: DecoupledIO[FetchPacket] = Decoupled(new FetchPacket)
  })

  // E06：把 Scala 数值转换成硬件常量，作为寄存器复位值。
  val pc: UInt = RegInit(resetVector.U(32.W))

  // E07：当前地址及对应的组合 ROM 数据。
  io.imemAddr := pc
  io.out.bits.pc := pc
  io.out.bits.inst := io.imemInst

  // E08：重定向当拍旧指令不能被接收，复位期间也不能交付。
  io.out.valid := io.imemValid && !io.redirectValid && !reset.asBool

  // E09：重定向 > 实际交付后前进 > 保持。复位由 RegInit 优先处理。
  when(io.redirectValid) {
    pc := io.redirectPC
  }.elsewhen(io.out.fire) {
    pc := pc + 4.U
  }

  // E10：对运行时硬件信号做断言；=== 的结果是 Chisel Bool。
  when(!reset.asBool && io.redirectValid) {
    assert(io.redirectPC(1, 0) === 0.U, "IFU: redirectPC must be 4-byte aligned")
  }
}
```

对照时重点检查：

| 题号 | 关键点与常见错误 |
|---|---|
| E01 | `UInt(32.W)` 是 32 位无符号类型；`UInt()` 没有明确写出本题要求的宽度。 |
| E02 | 上界是严格小于 2³²；使用 `BigInt` 避免普通 `Int` 的位宽/移位限制。 |
| E03 | `resetVector % 4 == 0` 也是可接受的写法；只检查地址范围不能保证对齐。 |
| E04 | 地址是 IFU 的输出；指令、内存有效标记和跳转通知都是输入。 |
| E05 | 不要在这里使用 `Flipped`，否则会反转生产方与消费方的方向。 |
| E06 | `UInt(32.W)` 本身不是寄存器；`Wire` 也不能替代保存 PC 的状态。 |
| E07 | 三条赋值描述持续连接，没有“先连接 PC，再运行一次 ROM”的软件顺序。 |
| E08 | 不要把 `ready` 当作“指令有效”的条件；不要在重定向时交付旧指令。 |
| E09 | `fire` 表示 `valid && ready`；只看其中之一会导致漏取或跳过指令。寄存器未赋新值时保持原值。 |
| E10 | 硬件切片用 `(1, 0)`，硬件比较用 `===`；参数检查用 Scala `==`。断言不等于异常处理。 |

</details>

<details>
<summary>第二阶段：5 道解释题参考回答</summary>

1. **`val` 固定的是 Scala 名称与硬件对象的绑定。** `RegInit` 创建的硬件寄存器仍能在时钟沿改变内容。
   `pc := ...` 描述寄存器更新逻辑，并没有给 Scala 的 `val pc` 重新绑定另一个对象。

2. **时钟沿前仍是旧 PC 和旧地址上的指令。** 重定向信号只决定下一次 PC 更新。
   如果不屏蔽当前输出有效信号，下游可能在同一个时钟沿接收旧指令。
   时钟沿后，新的 PC 经组合 ROM 的传播延迟，才得到目标地址上的指令。

3. **在无复位、无重定向、ROM 内容不变的前提下，PC 和指令保持不变，交付次数是 0。**
   下游不接收时不能推进 PC；恢复接收后才交付当前指令。
   若暂停期间有重定向，PC 应改成目标地址，这不算向下游交付了一条指令。

4. **不一定匹配。** 同步 RAM 返回的是之前采样地址上的数据，当前 PC 可能已经改变。
   需要保存请求对应的 PC、请求/响应有效状态，必要时缓存返回数据；
   重定向时还要识别并丢弃错误路径上的旧响应，不能直接套用组合读接口。

5. **IF/ID 中的旧路径指令可能继续译码、执行，甚至修改寄存器或内存。**
   IFU 改 PC 只改变后续取指位置，顶层还必须清除应当被冲刷的年轻指令的有效标记。
   本例在 IFU 屏蔽当前输出，并不能代替顶层已有流水级寄存器的冲刷。

</details>

<details>
<summary>第三阶段：暂停与单步取指参考实现</summary>

核心是新增一个状态位 `stepPending`，表示“有一次尚未完成的单步请求”。
仅用 `step` 直接控制输出，会在下游/ROM 等待时丢失一拍脉冲。

在基础答案上做以下三处修改，其他逻辑保留。

**1. 在 `io` 的 Bundle 内增加两个输入。**

```scala
val halt = Input(Bool())
val step = Input(Bool())
```

**2. 在 `pc` 寄存器之后增加状态和取指许可，并替换原来的 `io.out.valid` 赋值。**
注意删除基础版那一条 `io.out.valid := ...`，避免后面的赋值覆盖新增控制。

```scala
val stepPending = RegInit(false.B)

// 正常运行可以交付；暂停时，旧请求或本拍新请求可以提供一次许可。
val fetchAllowed = !io.halt || stepPending || io.step
io.out.valid := io.imemValid && !io.redirectValid && !reset.asBool && fetchAllowed
```

**3. 在 IFU 类内部增加请求状态更新。原来的 PC 更新逻辑无需修改。**

```scala
when(io.redirectValid || !io.halt) {
  // 重定向作废请求；回到正常运行也不保留旧的单步许可。
  stepPending := false.B
}.elsewhen(io.out.fire) {
  // 许可已经用掉。即使本拍又有 step，也不额外积攒一次请求。
  stepPending := false.B
}.elsewhen(io.step) {
  // 尚未交付：记住请求，等待 ROM 与下游。
  stepPending := true.B
}
// 无新请求、无交付时保持状态；复位时 RegInit 优先将其清零。
```

为什么这样写：

- `fetchAllowed` 是组合信号，所以新 `step` 同拍遇到数据有效且下游可接收时就能交付。
- `stepPending` 是寄存器，所以 `step` 脉冲消失之后仍能保留未完成请求。
- 状态更新先处理清除，再处理交付，最后处理新请求，符合题目对重定向和请求合并的约定。
- 重定向仍由 PC 的原更新分支处理，即使暂停且没有单步许可，目标地址也不会丢失。
- 这里使用可撤销的 `Decoupled` 接口；重定向会屏蔽有效信号并取消旧路径数据。

对于题目给出的 0～4 拍，`stepPending` 在每拍时钟沿后的值依次为：

| 拍 | stepPending | 原因 |
|---|---|---|
| 0 | false | 暂停且没有请求 |
| 1 | true | 请求到来，但 ROM 数据尚未有效 |
| 2 | true | 请求仍在等待下游 |
| 3 | false | 完成一次交付，消耗请求 |
| 4 | false | 没有新请求，继续暂停 |

扩展接口后，基础测试的 `defaults` 中还要增加：

```scala
dut.io.halt.poke(false.B)
dut.io.step.poke(false.B)
```

检查自己的实现是否出现这些问题：

- 只保持 PC，却仍允许输出交付，导致下游重复收到同一条指令。
- 只使用 `step` 脉冲，没有保存等待中的请求。
- 已经交付却没有清除请求，导致多取一条指令。
- 重定向没有清除请求，意外在新目标处执行了旧的单步请求。
- 同拍有 `fire` 和 `step` 时，先设置请求，导致多保留一次许可。

</details>
