# EXU 结果缓存：修正版与空缓存直通对比

更新日期：2026-10-14。根据你的原稿，提供两个能直接运行的独立版本：

- [EXUBuffered.scala](../EXUBuffered.scala)：符合原题，先保存到寄存器，下一周期输出。
- [EXUFlowThrough.scala](../EXUFlowThrough.scala)：实现你提出的直通思路，空缓存时可同拍交付。

两者都实例化已有 EXU，使用相同 ExecuteIO。基础 EXU 无需改动。

## 你对“少等一拍”的理解

缓存为空、输入有效、下游 ready 时，直通版本确实少经过一个寄存器边界，可以在当前周期
传播计算结果，并在本周期结束的时钟沿交付。它不是零传播延迟，只是不用等待额外一个时钟沿。
原题要求先保存，是为了练习一个有明确寄存器边界的流水级；直通是另一种有效选择。

| 比较 | EXUBuffered | EXUFlowThrough |
|---|---|---|
| 空缓存且输入有效、下游 ready | 先接收，下一周期输出 | 当前周期直通交付 |
| 空缓存且下游暂停 | 接收一条保存，下一周期输出有效 | 当前输出已有效但未交付，在沿保存，以后继续输出 |
| 满且下游暂停 | 保持旧结果，拒收新结果 | 相同 |
| 满且旧普通结果交付 | 可同拍接收新结果替换 | 相同，不能绕过旧结果 |
| 上游没新指令但缓存非空 | 仍可独立交付旧结果 | 相同 |
| 旧缓存跳转交付 | 拒收年轻指令并重定向 | 相同 |
| 空缓存的当前跳转 | 下一周期交付才重定向 | 同拍交付即可重定向 |
| 持续流量下的最高交付率 | 普通指令每拍一条 | 普通指令每拍一条 |

直通减少的是空缓存情况下的延迟，不意味着吞吐率翻倍。寄存器输出通常能切短数据组合路径，
直通则把上游数据经过 EXU 和选择逻辑直接送到下游；哪个运行得更快，还需看综合后的时钟频率与实际停顿。
两个示例的满缓存接收逻辑均仍依赖下游 ready，所以不能声称原题版本完全切断了 ready 的组合路径。
如果这个缓存承担 EX/MEM 流水寄存器的角色，采用直通后还需要重新确认整个 CPU 的级间时序。

## 原稿到修正版逐项对应

| 原稿写法或意图 | 修正版如何表达 | 为什么 |
|---|---|---|
| count=1 空、count=0 满 | full=false 空、full=true 满 | 一位硬件寄存器就能保存状态，不需要加减计数 |
| 普通 val count | RegInit(false.B) | 状态跨时钟沿保存，复位回到空 |
| value 代表保存结果 | ExecutePacket 类型的寄存器 | PC、rd、访存控制、异常信息都必须跟随结果 |
| while 等待 ready | 组合条件 + when 更新寄存器 | Scala while 是生成电路时的软件循环，不能表示硬件等下一拍 |
| 对已有硬件信号用 = | 用 := 驱动它 | = 用于定义 Scala 名字；:= 建立硬件连接或指定寄存器下一状态 |
| core.io.fire | core.io.out.fire | fire 属于具体的 Decoupled 端口，ExecuteIO 整体没有单一交付事件 |
| 只要 ready 就改 count | 仅在真正 fire 时更新状态 | ready 表示允许，不代表有效数据真的到来 |
| io.in.valid 决定旧结果能否输出 | full 决定缓存输出有效性 | 上游没有下一条时，最后一条缓存结果也必须能排空 |
| io <> core.io 整体直连 | 输入连接到 core，输出单独选择 | 需要在中间保存结果、保持顺序并延后重定向 |
| ready 时先给 value 再接 core | 满时固定输出旧结果；新结果只保存 | 同一输出端不能在一个时钟沿交付两条 |

## 先读原题修正版的四块逻辑

1. `full/value/savedRedirect/savedTarget`：保存是否有结果、结果包及跳转信息。
2. `io.out.*`：缓存内容对外输出，valid 由 full 决定；flush/reset 屏蔽传输。
3. `canAccept`：告诉内部 EXU 缓存是否能接收。空时能接收；满时旧普通结果交付可替换。
4. 两个 `when(...fire)`：旧结果交付时释放位置，新结果进入时保存。两个事件同时发生，后写的入队赋值优先，缓存依然为满。

不要把这些条件块理解成“一段执行完之后才运行下一段硬件”。组合信号共同决定本拍行为，
寄存器在时钟沿更新。同一寄存器多个赋值的源码顺序用于定义优先级。

`core.io.in <> io.in` 会把输入包/valid 送到 core，并把 core 的输入 ready 返回给上游。
`core.io.out.ready` 表示内部缓存能否接收，和外部下游 `io.out.ready` 不一定相等。
子模块的 clock/reset 由普通 Module 层次默认连接，flush 则必须明确连接。

## 再看直通版仅有的两个核心变化

第一处，输出来源由缓存状态选择：

```scala
io.out.bits := Mux(full, value, core.io.out.bits)
```

- full=true：必须先输出缓存中的 A，不能被当前新输入 B 覆盖。
- full=false：没有旧包，可以输出 core 对当前输入的计算结果。

第二处，接收输入后未必需要保存：

```scala
val needSave = core.io.out.fire && (full || !io.out.fire)
```

| 周期开始状态 | 是否接收新输入 | 是否输出交付 | 是否需要保存新结果 |
|---|---:|---:|---:|
| 空 | 是 | 是 | 否，刚输入的就是刚输出的，不能留一份重复发 |
| 空 | 是 | 否 | 是，下游接不走，需要记住 |
| 满 | 是 | 是 | 是，输出的是旧 A，输入的新 B 留到下一拍 |
| 满 | 否 | 是 | 否，旧 A 已交付，变空 |
| 空/满 | 否 | 否 | 不改变状态 |

正常运行时，满且没有输出交付不允许再接收新输入，所以没有“满、输入是、输出否”的合法事件组合。

## 跳转的两个交付事件

- `core.io.out.fire`：当前输入的计算结果被包装模块接收，可能只是进入内部缓存。
- `io.out.fire`：包装模块选中的结果被外部下游接收，这才是对外重定向的时机。

如果是空缓存直通的 JAL，两次交付可以同拍发生，允许这条 JAL 的输入交付并同时重定向。
如果是缓存里的旧 JAL 正在输出，那么新输入可能是错误路径，必须拒收。
因此 canAccept 检查的是 `full` 和 **已保存的** savedRedirect，不是简单地把所有 redirectValid
反向接到输入 ready；后者可能连当前直通的 JAL 自己都禁止，还形成组合反馈。

flush/reset 会使当拍不传输，状态在相应时钟沿清空。故障包仍交付且带故障标记；
完整异常控制和错误路径清理仍由未来顶层完成。

## 运行命令

在项目根目录：

```sh
source ~/Downloads/cpu-practice-tools/env.sh

# 原题：输入先保存，下一周期输出
scala-cli test EXUBuffered.scala tests-exu-buffered --server=false --test-framework org.scalatest.tools.Framework

# 你的直通思路：独立验收空缓存同拍输出
scala-cli test EXUFlowThrough.scala tests-exu-flow --server=false --test-framework org.scalatest.tools.Framework
```

两个版本的延迟约定不同，不能用原题中“空缓存当拍 out.valid=false”的断言验收直通版本。
生成并检查 RTL：

```sh
scala-cli run EXUBuffered.scala --server=false --main-class GenerateEXUBuffered
verilator --lint-only --top-module EXUBuffered generated/exu-buffered/EXUBuffered.sv

scala-cli run EXUFlowThrough.scala --server=false --main-class GenerateEXUFlowThrough
verilator --lint-only --top-module EXUFlowThrough generated/exu-flow/EXUFlowThrough.sv
```

具体测试结果及范围见 [EXU验证结果.md](EXU验证结果.md)。

## 你的原稿（保留便于对照）

<details>
<summary>展开查看修改前的完整草稿，其中的语法和逻辑问题尚未修正</summary>

```scala
//> using file EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._

// 进阶题：基础 EXU 通过后，再实现单项结果缓存。
// 只给接口；题目、时序、独立测试命令和参考答案见 exercises/EXU练习.md。
class EXUBuffered extends Module {
  val io = IO(new ExecuteIO)

  val core = Module(new EXU)
  val value = RegDefault(0.U(32.W))
  val ready = WireDefault(false.B)
  val count = 1

  while(io.in.valid && io.out.ready){
    while(count == 0){
      while(core.io.fire){
        ready:=false.B
      }
      io.out.bits = value
      //包含重定向的输出
      count++
    }else{
      io <> core.io
    }

  }
  
  while(!io.out.ready){
    while(count == 0){}
    while(count == 1){
      ready := true.B
      count--
    }

    io.in <> core.io.in
    value := core.out.bits
    //value只是代表，这里假设也包含了重定向等的存储。
    core.io.out.ready := ready
 
  }

}
```

</details>

原稿另有本地备份：`.exercise-backup/EXUBuffered.scala.before-comparison-20261014-a7y0y3lz.reference`。
