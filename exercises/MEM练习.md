# MEM 访存级：按需求独立实现

这次继续采用 EXU 的方式：**给出接口和可验收的行为，你自己设计内部逻辑**。
练习最初要求在 `MEM.scala` 中替换 `???`，不用现在学习编写测试。完整参考答案放在文末折叠区域。
建议先完成 M01～M05，再补 M06～M07，基础通过后再写独立的 `MEMFast.scala`。

2026-10-16：已基于你的四状态草稿补全基础 `MEM.scala`，16 项测试全部通过。
下面保留原始需求和参考答案供你对照；参考答案采用另一种结果保存方式，接口行为相同。
进阶 `MEMFast.scala` 仍保留练习占位，当前修改与验证记录见 [MEM验证结果.md](MEM验证结果.md)。

## 本次范围

沿用当前 IDU/EXU 的教学子集，MEM 只处理 **LW、SW 和非访存结果**，不新增指令。
`ExecutePacket.memAddr` 已经是 EXU 算好的字节地址；`storeData` 是要写入内存的数据。
不能再把地址加一次，也不要重新解析 `inst`；它在本级只是跟随指令的诊断信息。

这里的 MEM 是访存控制器，外部 RAM 是另一个模块，测试暂时扮演外部 RAM 和下游 WB。
本次使用独立请求/响应接口，不能沿用 IFU“给组合 ROM 地址，当拍直接读取”的假设。

```mermaid
flowchart LR
    EXU["EXU 或 EX/MEM"] -->|ExecutePacket| MEM["MEM 访存控制器"]
    MEM -->|MemoryPacket| WB["MEM/WB 或 WB"]
    MEM -->|req 请求| RAM["外部数据内存"]
    RAM -->|resp 响应| MEM
```

只允许一条指令在本模块内执行，一次最多一个未完成的内存请求。
这是阻塞式、多周期 MEM：不要求每拍接收，也不支持输出交付时同拍换入下一条。
内部已经包含保存输入、保存结果的寄存器，将来接顶层时要统一安排流水寄存器边界。
原来的完整访存路线图保存在 `.exercise-backup/MEM.scala.before-exercise`。
LB/LBU/LH/LHU、SB/SH、Cache、AXI、跨字访问和完整异常提交留到后续，不在这次验收范围内。

## 固定接口：四种 fire 不要混淆

`MemoryIO` 中所有方向都以 MEM 为参照：

| 接口 | MEM 的角色 | 交付事件代表什么 |
|---|---|---|
| `in`：Flipped Decoupled ExecutePacket | 消费者，输出 ready | `in.fire`：MEM 收到一条上游指令 |
| `req`：Decoupled MemoryRequest | 生产者，输出 valid/bits | `req.fire`：外部内存接受一个请求 |
| `resp`：Flipped Decoupled MemoryResponse | 消费者，输出 ready | `resp.fire`：MEM 接受对应的内存响应 |
| `out`：Decoupled MemoryPacket | 生产者，输出 valid/bits | `out.fire`：下游接收这条指令的完成包 |

每个 `fire = valid && ready`。**输入被接收，不等于内存请求已经被接受；请求被接受，也不等于访问已经完成。**
`flush` 是额外输入，含义是当前 MEM 指令被外部控制取消，规则见 M06。
普通 EXU 分支只应冲刷更年轻的指令，不能把它的 redirect 直接接到更老 MEM 的 flush。

### 请求 MemoryRequest 与响应 MemoryResponse

| 请求字段 | 位宽 | LW | SW |
|---|---:|---|---|
| addr | 32 | 保存的 memAddr | 保存的 memAddr |
| write | 1 | false | true |
| wdata | 32 | 0 | 保存的 storeData |
| wmask | 4 | 0000 | 1111 |

`addr` 是字节地址。本题仅允许四字节对齐访问；不能先清除地址低两位来掩盖错误。
使用小端、32 位数据口，`wmask(i)` 对应地址 `addr+i` 的字节；SW 写满四个字节，无须移位。
读数据由 `resp.bits.rdata` 提供；`resp.bits.error` 表示本次访问失败。
SW 也必须获得一次响应，只是不使用 rdata。**写请求的响应表示成功或失败；发送请求不代表已经收到确认。**

这是本项目的教学协议，不是 AXI：

1. 请求生产者不得等 ready 才给 valid；请求被背压时保持 valid 和所有 bits，直到 fire 或明确的 flush/reset 取消。
2. 响应生产者同样不得等 ready 才给 valid；响应必须保持到 resp.fire，不能只发一个会错过的脉冲。
3. 每个接受的请求恰好对应一个响应，不乱序、不重复。基础测试的响应最早在 req.fire 后的下一周期出现。
4. 基础 MEM 在请求接受当拍不接响应。若外部已经算好数据，也要把它保留到后续握手。
5. 一条请求接受后，在其响应到达前不允许发新请求。不使用事务 ID。
6. flush 可以撤销尚未被接受的请求；请求已经接受后，flush 不会撤销外部事务或其响应。
7. reset 是两端共同复位：外部内存也清除未完成的请求/响应，解除复位后不会再发旧响应。内存内容是否清零由外部实现决定。
8. 外部内存的 req.ready 不能经组合路径依赖 MEM 的 resp.ready，避免在进阶版构成组合环。

这些保持与取消规则是本练习的协议约定；`Decoupled` 本身只提供 ready/valid/bits 和 fire，
不会自动生成缓存，也不会自动检查数据保持。参见 [Chisel 接口说明](https://www.chisel-lang.org/docs/explanations/interfaces-and-connections)。

### 输出 MemoryPacket

| 字段 | 含义 |
|---|---|
| pc / inst / rd | 始终保留本条输入的元数据，包括不写回或出现异常时 |
| result | 非访存：原 result；LW 成功：rdata；SW 或任意故障：0 |
| regWrite | 是否允许未来写回寄存器，并不是“本拍已经写回” |
| illegal | 上游 illegal，或 memRead 与 memWrite 同时为真 |
| targetMisaligned | 原样保留 EXU 给出的标记 |
| addrMisaligned | 本级发现正常 LW/SW 地址低两位非零 |
| accessFault | 本次内存响应 error；没有访问或访问成功时为 false |

本题只传递故障标记，不实现 trap 向量、CSR、故障地址寄存器或精确异常提交。
因此异常流水项依然需要 `out.valid`，由将来的后级/顶层识别；不能把它当成没有指令。

## M01～M05：基础行为

### M01：接受并记住一条指令

空闲时，无论 out.ready、req.ready 是否为真，都可以接收一条输入。
只在 in.fire 时保存输入。接受后的等待期间，上游可以换成别的指令，你仍须使用已保存的地址、数据、rd、控制和元数据。
忙碌时 in.ready=false，不能覆盖当前指令。

### M02：分类与故障优先级

依次判断：

1. `illegal = 输入 illegal || (memRead && memWrite)`，并原样保留 targetMisaligned。
2. 只有没有上述两种故障、且 memRead 或 memWrite 为真时，才检查地址低两位，生成 addrMisaligned。
3. 任意本地故障：不发送请求，result=0、regWrite=false，下一拍使异常包的 out.valid=true。
4. 非访存：下一拍使 out.valid=true 并提供原 result；regWrite 为输入 regWrite 且 rd 非零。
5. 正常 LW/SW：进入请求阶段。不要根据 regWrite 决定是否访存。

输出有效不等于已经交付：以上结果仍需等到 out.ready=true，才发生 out.fire。

非访存指令即使带着低两位非零的无关 memAddr，也不能报数据地址异常。
本题选择把非对齐访问报告为故障，不要求偷偷拆成两次访问；这是执行环境的实现选择，
不表示 RISC-V 在所有实现上都禁止非对齐访问。
LW 的 rd 即使是 x0，也必须执行访问并处理其错误，只禁止最后写 x0。
这两点与 [RV32I 访存规则](https://docs.riscv.org/reference/isa/v20260120/unpriv/rv32.html) 一致。

### M03：发出一次请求

输入接受后的下一周期才允许 req.valid=true，不能输入当拍直通发请求。
req.ready=false 时持续保持请求内容；req.fire 后撤销 req.valid，进入等待响应阶段。
无论响应等几拍、下游暂停几拍，都不能再次发送该请求，尤其不能重复执行 SW。

### M04：等待内存响应

基础版只在请求接受后的下一周期起使能 resp.ready。
收到响应与 out.ready 无关：即使下游暂停，也要先接收并保存响应，下一周期再对外展示结果。

| 已接受的请求 | 响应成功 | 响应 error=true |
|---|---|---|
| LW | result=rdata；regWrite=保存的 regWrite 且 rd 非零 | accessFault=true、result=0、regWrite=false |
| SW | result=0、regWrite=false | accessFault=true、result=0、regWrite=false |

SW 即使误带输入 regWrite=true 也不能写寄存器。
LW 在 regWrite=false 或 rd=0 时仍保留成功的加载值作为 result，便于观察，但 regWrite 必须为 false。

### M05：等待下游交付

输出只从保存的完成包产生，不能继续跟随当前 resp.bits 或 in.bits。
out.valid=true、out.ready=false 时，整个包保持稳定，包括全部故障标记。
只有 out.fire 后才释放当前指令，下一周期重新允许输入；不要求同拍替换。
out.valid=false 或 req.valid=false 时，相应 bits 不作清零要求。

无等待的基础 LW 时序如下。表中“拍末”表示该周期结束的有效时钟沿：

| 周期 | 当前工作 | 本拍允许的事件 | 拍末之后 |
|---|---|---|---|
| N | 空闲 | in.fire | 保存输入 |
| N+1 | 发送请求 | req.fire，resp.ready=false | 记住请求已接受 |
| N+2 | 等待响应 | resp.fire，out.valid=false | 保存加载值和元数据 |
| N+3 | 交付结果 | out.fire，in.ready=false | 回到空闲 |
| N+4 | 空闲 | 可接下一条输入 | — |

req.ready、resp.valid、out.ready 各自都可能让对应阶段停留多个周期。
非访存/本地异常直接从 N 的输入交付转到 N+1 的结果交付。

## M06：flush，取消与排空

flush 当拍一律使 in.ready、req.valid、out.valid 为 false。
**resp.ready 是例外：请求已发出时仍须接走旧响应。**

| flush 到来时的进度 | 行为 |
|---|---|
| 空闲 | 不接受输入，保持空闲 |
| 请求尚未接受 | 取消请求；即使 req.ready 当拍为真也不能发生 req.fire |
| 请求已接受、响应未收到 | 记住“本条已取消”，继续等待并接走旧响应；不能接新输入 |
| 已有完成包等下游 | 取消完成包；即使 out.ready 当拍为真也不能发生 out.fire |

被取消请求的响应只排空，不产生任何 out.valid；随后回空闲。
flush 可能只高一拍，因此必须记住取消状态，不能解除 flush 就忘掉这件事。
若 flush 和 resp.fire 同拍发生，响应同样丢弃，下一拍即可回空闲。

例子：

| 周期 | 事件 | 能接新指令吗 | 旧指令能输出吗 |
|---|---|---:|---:|
| N | 请求 A 已被接受 | 否 | 否 |
| N+1 | flush=1，A 的响应未到 | 否 | 否 |
| N+2 | flush=0，A 的响应仍未到 | 否 | 否 |
| N+3 | 接走 A 的响应并丢弃 | 否 | 否 |
| N+4 | 空闲 | 是 | 否 |

为什么不能直接回空闲？没有事务 ID，下一条 B 可能把 A 的迟到响应当成自己的结果。
另外，已经被内存接受的 SW 可能已经修改了内存，flush 无法撤销这个副作用。
本题只取消后续完成包；未来精确异常设计必须在发出 store 之前约束它是否允许产生副作用。

## M07：reset

reset 当拍关闭 in.ready、req.valid、resp.ready、out.valid；采样复位的时钟沿清除内部有效状态。
解除复位后回空闲，旧请求/结果不能复活。这里与 flush 的不同点是：reset 同时清空外部总线的未完成事务，
所以不需要继续排空；单独复位 MEM 而内存仍返回旧响应不在本题契约内。

## 实现提示：需要时再看

<details>
<summary>状态与寄存器提示，不是完整答案</summary>

可以划分四种状态：Idle（空闲）、Send（请求未接受）、Wait（请求已接受）、Done（结果已准备好）。
状态编码可以用 Enum/ChiselEnum，也可以用等价寄存器组合，但必须满足上面的公开时序。
本题不要求流水结果直通：先把请求、响应和结果三次交付分清楚。

至少想清楚这几项如何跨周期保存：
输入 ExecutePacket、输出 MemoryPacket、当前进度、等待响应时是否已被 flush 取消。
完整 Bundle 可以放在 RegInit 中，记住我们在 EXU 缓存中使用过的方式。

Scala while 不能表示等待硬件信号变化；用寄存器记录进度，用 when/switch 描述状态变化。
Reg 在某个条件下没有赋新值时保持原值。更多语法示例见
[Chisel 寄存器说明](https://www.chisel-lang.org/docs/explanations/sequential-circuits)、
[Chisel 状态机示例](https://www.chisel-lang.org/docs/cookbooks/cookbook#how-do-i-create-a-finite-state-machine-fsm)。

</details>

## 运行测试

项目根目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test MEM.scala tests-mem --server=false --test-framework org.scalatest.tools.Framework
```

16 项基础测试已提供，检查公开端口，不要求变量名、状态编码或实现写法与参考答案相同。
按阶段调试时可以用 ScalaTest 的名称筛选，例如只运行名称中含 LW 的测试：

```sh
scala-cli test MEM.scala tests-mem --server=false --test-framework org.scalatest.tools.Framework -- -z LW
```

若待练习文件仍保留 `???`，测试会在电路生成时出现 NotImplementedError；这表示练习尚未实现。
当前基础 MEM 已补全，进阶 MEMFast 仍有占位。全部替换后再看 passed/failed 与具体信号差异。
Scala 2 测试运行器回退、ScalaTest/Chisel 可升级及多文件 directives 提示与功能失败不同，不用升级工具来消除它们。

生成并检查 RTL：

```sh
scala-cli run MEM.scala --server=false --main-class GenerateMEM
verilator --lint-only --top-module MEM generated/mem/MEM.sv
```

本题显式列出 EXU/IDU/IFU 的源文件依赖，避免 Scala CLI 不处理链式 using file 的限制。
不要用 `scala-cli test .` 把未完成的进阶题一并加载。
当前实现与练习参考答案的验收记录见 [MEM验证结果.md](MEM验证结果.md)。

## 解释题

1. 为什么 req.fire 后还不能立刻认为 LW 或 SW 已经完成？
2. 如果 req.valid 一直保持为真、req.ready 也一直为真，连续三拍会接受几个请求？
3. 为什么等待响应时，即使上游换了地址，MEM 仍要使用自己保存的 pc/rd？
4. 为什么 out.ready=false 时仍可以接受一次响应？需要保存哪些内容？
5. 为什么 rd=x0 不能省略 LW？为什么 SW 必须强制 regWrite=false？
6. flush 已发请求时，如果直接回空闲，下一条指令可能收到谁的数据？
7. flush 与 resp.fire 同拍，为什么只检查上拍的 killed 寄存器还不够？
8. 为什么普通 EXU 的跳转不能冲刷更老的 MEM？为什么取消 SW 完成包不能撤销写入？

## 进阶实践：支持请求当拍响应

在独立的 `MEMFast.scala` 中实现，保留基础 MEM。
接口完全相同，允许内存在 req.fire 当拍就提供有效响应，也兼容任意延迟的响应。
这类似你在 EXU 中思考的降低延迟，不过本题优化的是内存请求/响应之间的等待。

要求：

1. 输入仍先保存，下一周期才能发请求；输出仍在 resp.fire 后的下一周期有效，不要求整级直通。
2. 请求还没有被接受时，不能接走任何响应；仅 req.valid=true 不够，必须确认 req.fire。
3. req.fire 与 resp.fire 同拍发生时，保存响应并转到结果阶段，不能再多等一个响应。
4. req.fire 当拍没有响应，则按基础版继续等待，不能重复请求。
5. 延续全部基础行为：非访存、本地故障、x0、访问错误、背压保持、flush 排空与共同 reset。
6. 外部 req.ready 不得组合依赖本模块 resp.ready；快响应有效信号也不能等 resp.ready 才产生。

快响应的最短时序：

| 周期 | 事件 |
|---|---|
| N | 接收输入 |
| N+1 | 接受请求，同时接收响应 |
| N+2 | 交付结果 |
| N+3 | 可接下一条输入 |

思考：如果在 Send 状态无条件 resp.ready=true，会错误接受什么？
如果使用 req.valid 而不是 req.fire 来开放 resp.ready，又会在 req.ready=false 时出什么问题？

10 项进阶测试独立检查快响应及基础行为，不需要你现在编写测试代码。

```sh
scala-cli test MEMFast.scala tests-mem-fast --server=false --test-framework org.scalatest.tools.Framework
scala-cli run MEMFast.scala --server=false --main-class GenerateMEMFast
verilator --lint-only --top-module MEMFast generated/mem-fast/MEMFast.sv
```

## 参考答案

<details>
<summary>基础 MEM 完整参考实现：完成或卡住后再展开</summary>

保留 MEM.scala 中已有的导入、四个 Bundle 和生成入口，只替换 class MEM。
参考答案选择四状态实现，已用同一套测试验证，但不是唯一写法。

```scala
class MEM extends Module {
  val io = IO(new MemoryIO)

  // 状态是寄存器，switch 描述各状态的硬件行为，不是软件等待循环。
  val idle :: send :: waitResp :: done :: Nil = Enum(4)
  val state = RegInit(idle)
  val pending = RegInit(0.U.asTypeOf(new ExecutePacket))
  val completed = RegInit(0.U.asTypeOf(new MemoryPacket))
  val killed = RegInit(false.B)
  val active = !reset.asBool

  io.in.ready := (state === idle) && !io.flush && active
  io.req.valid := (state === send) && !io.flush && active
  io.req.bits.addr := pending.memAddr
  io.req.bits.write := pending.memWrite
  io.req.bits.wdata := Mux(pending.memWrite, pending.storeData, 0.U)
  io.req.bits.wmask := Mux(pending.memWrite, "b1111".U, 0.U)
  // Wait 中即使 flush 也必须排空已发请求的响应；reset 则由两端共同清空。
  io.resp.ready := (state === waitResp) && active
  io.out.valid := (state === done) && !io.flush && active
  io.out.bits := completed

  // 接收时先构造元数据/本地异常包；绝不重新解析 inst。
  val p = io.in.bits
  val isMem = p.memRead || p.memWrite
  val illegal = p.illegal || (p.memRead && p.memWrite)
  val badAddr = !illegal && !p.targetMisaligned && isMem && (p.memAddr(1, 0) =/= 0.U)
  val localFault = illegal || p.targetMisaligned || badAddr
  val initial = WireDefault(0.U.asTypeOf(new MemoryPacket))
  initial.pc := p.pc
  initial.inst := p.inst
  initial.rd := p.rd
  initial.illegal := illegal
  initial.targetMisaligned := p.targetMisaligned
  initial.addrMisaligned := badAddr
  when(!localFault) {
    initial.result := Mux(isMem, 0.U, p.result)
    initial.regWrite := p.regWrite && (p.rd =/= 0.U) && !p.memWrite
  }

  // 响应内容只在 resp.fire 时存入 completed 结果寄存器；此处不写通用寄存器堆。
  val response = WireDefault(completed)
  response.accessFault := io.resp.bits.error
  response.result := Mux(io.resp.bits.error || !pending.memRead, 0.U, io.resp.bits.rdata)
  response.regWrite := !io.resp.bits.error && pending.memRead &&
    pending.regWrite && (pending.rd =/= 0.U)

  when(io.flush && (state =/= waitResp)) {
    // 尚未发请求，或已经收到响应：可以直接取消。
    state := idle
    killed := false.B
  }.otherwise {
    switch(state) {
      is(idle) {
        when(io.in.fire) {
          pending := p
          completed := initial
          killed := false.B
          state := Mux(!localFault && isMem, send, done)
        }
      }
      is(send) {
        when(io.req.fire) {
          state := waitResp
        }
      }
      is(waitResp) {
        // flush 可能只持续一拍，需要跨拍记住本条已被取消。
        when(io.flush) { killed := true.B }
        when(io.resp.fire) {
          // 同拍 flush 必须直接看 io.flush，不能只看尚未更新的 killed。
          when(killed || io.flush) {
            state := idle
            killed := false.B
          }.otherwise {
            completed := response
            state := done
          }
        }
      }
      is(done) {
        when(io.out.fire) { state := idle }
      }
    }
  }
}
```

</details>

<details>
<summary>进阶 MEMFast 完整参考实现</summary>

只替换 MEMFast.scala 中的 class MEMFast。与基础版相比，关键变化有两处：
Send 中仅 req.fire 成立才开放 resp.ready；Send 中若同时收到响应，直接保存结果进入 Done。
它复用数据类型，但不实例化基础 MEM，因为基础模块的请求/响应等待逻辑藏在其内部。

```scala
class MEMFast extends Module {
  val io = IO(new MemoryIO)

  // 状态是寄存器，switch 描述各状态的硬件行为，不是软件等待循环。
  val idle :: send :: waitResp :: done :: Nil = Enum(4)
  val state = RegInit(idle)
  val pending = RegInit(0.U.asTypeOf(new ExecutePacket))
  val completed = RegInit(0.U.asTypeOf(new MemoryPacket))
  val killed = RegInit(false.B)
  val active = !reset.asBool

  io.in.ready := (state === idle) && !io.flush && active
  io.req.valid := (state === send) && !io.flush && active
  io.req.bits.addr := pending.memAddr
  io.req.bits.write := pending.memWrite
  io.req.bits.wdata := Mux(pending.memWrite, pending.storeData, 0.U)
  io.req.bits.wmask := Mux(pending.memWrite, "b1111".U, 0.U)
  // Wait 中即使 flush 也必须排空已发请求的响应；reset 则由两端共同清空。
  // 发请求当拍只有 req.fire 成立，才能接受属于本次请求的快响应。
  io.resp.ready := active && ((state === waitResp) || ((state === send) && io.req.fire))
  io.out.valid := (state === done) && !io.flush && active
  io.out.bits := completed

  // 接收时先构造元数据/本地异常包；绝不重新解析 inst。
  val p = io.in.bits
  val isMem = p.memRead || p.memWrite
  val illegal = p.illegal || (p.memRead && p.memWrite)
  val badAddr = !illegal && !p.targetMisaligned && isMem && (p.memAddr(1, 0) =/= 0.U)
  val localFault = illegal || p.targetMisaligned || badAddr
  val initial = WireDefault(0.U.asTypeOf(new MemoryPacket))
  initial.pc := p.pc
  initial.inst := p.inst
  initial.rd := p.rd
  initial.illegal := illegal
  initial.targetMisaligned := p.targetMisaligned
  initial.addrMisaligned := badAddr
  when(!localFault) {
    initial.result := Mux(isMem, 0.U, p.result)
    initial.regWrite := p.regWrite && (p.rd =/= 0.U) && !p.memWrite
  }

  // 响应内容只在 resp.fire 时存入 completed 结果寄存器；此处不写通用寄存器堆。
  val response = WireDefault(completed)
  response.accessFault := io.resp.bits.error
  response.result := Mux(io.resp.bits.error || !pending.memRead, 0.U, io.resp.bits.rdata)
  response.regWrite := !io.resp.bits.error && pending.memRead &&
    pending.regWrite && (pending.rd =/= 0.U)

  when(io.flush && (state =/= waitResp)) {
    // 尚未发请求，或已经收到响应：可以直接取消。
    state := idle
    killed := false.B
  }.otherwise {
    switch(state) {
      is(idle) {
        when(io.in.fire) {
          pending := p
          completed := initial
          killed := false.B
          state := Mux(!localFault && isMem, send, done)
        }
      }
      is(send) {
        when(io.req.fire) {
          when(io.resp.fire) {
            completed := response
            state := done
          }.otherwise {
            state := waitResp
          }
        }
      }
      is(waitResp) {
        // flush 可能只持续一拍，需要跨拍记住本条已被取消。
        when(io.flush) { killed := true.B }
        when(io.resp.fire) {
          // 同拍 flush 必须直接看 io.flush，不能只看尚未更新的 killed。
          when(killed || io.flush) {
            state := idle
            killed := false.B
          }.otherwise {
            completed := response
            state := done
          }
        }
      }
      is(done) {
        when(io.out.fire) { state := idle }
      }
    }
  }
}
```

</details>

<details>
<summary>解释题参考要点</summary>

1. req.fire 只是内存收下请求，执行可能还需要多个周期，成功与否也要通过响应得知。
2. 三次。每个周期的 fire 都是一次独立交付，不会自动识别“相同地址就是重复请求”。
3. 输入的归属以 in.fire 为准，之后上游可推进；当前事务需要独立保存元数据。
4. 内部有一个结果位置可接住响应，要保存数据、pc、inst、rd、写回控制及所有故障标记。
5. x0 不接受寄存器写回，但访问仍可能产生错误/外设副作用。SW 只写内存，不写通用寄存器。
6. 旧 A 的响应可能被误认成新 B 的响应。必须记住取消并排空，再接 B。
7. 寄存器在沿后才更新，同一沿到来的 flush 还不在旧 killed 中，必须同时考虑当前 flush。
8. 顺序流水线中 MEM 指令比 EXU 的分支更老，不能被该分支取消；外部已经发生的写入无法靠清 valid 撤销。

</details>
