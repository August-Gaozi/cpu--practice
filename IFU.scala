//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations

/*
 * IFU 学习实现：已完成 E01～E10 和 halt/step 实践题。
 * 保留题号便于复习，题目与参考答案见 exercises/IFU练习.md。
 * 基础取指与单步扩展共 18 项测试通过。
 *
 * 约定：RV32I，32 位字节地址，组合读 ROM，IF/ID 寄存器由顶层管理。
 * imemInst 必须属于当前 imemAddr；imemValid 不是历史取指请求的响应。
 * 请保留类名、端口名和参数名，以便运行已有测试。
 */

import chisel3._
import chisel3.util.{Decoupled, DecoupledIO}
import _root_.circt.stage.ChiselStage

class FetchPacket extends Bundle {
  // E01：定义 32 位无符号 PC 和指令字段。Bundle 本身是否带存储能力？
  val pc: UInt = UInt(32.W)
  val inst: UInt = UInt(32.W)
}

class IFU(resetVector: BigInt = BigInt("80000000", 16)) extends Module {
  // E02：检查入口是否落在 32 位无符号地址范围内。注意上界和 Scala 数值类型。
  require(0 <= resetVector && resetVector < (BigInt(1) << 32), "入口必须是 32 位地址")

  // E03：检查入口是否按 4 字节对齐，可用你认为清晰的等价表达式。
  require((resetVector & 3) == 0, "RV32I 入口必须按 4 字节对齐")

  val io = IO(new Bundle {
    // E04：补全类型构造、位宽和方向。这里所有方向均以 IFU 为参照。
    // IFU 发出取指地址，接收这个地址上的指令和有效标记。
    val imemAddr: UInt = Output(UInt(32.W))
    val imemInst: UInt = Input(UInt(32.W))
    val imemValid: Bool = Input(Bool())

    // 给IFU增加halt和step输入
    val halt: Bool = Input(Bool())
    val step: Bool = Input(Bool())

    // EXU/顶层通知 IFU 发生重定向，并给出新的目标地址
    val redirectValid: Bool = Input(Bool())
    val redirectPC: UInt = Input(UInt(32.W))

    // E05：创建向下游发送 FetchPacket 的标准握手接口。
    // 先说清楚 valid、ready、bits 的方向，再补全右侧。
    val out: DecoupledIO[FetchPacket] = Decoupled(new FetchPacket())
  })

  // E06：创建 PC 寄存器，宽度 32 位，复位值来自 resetVector。
  // resetVector 的 Scala 值如何用于硬件？这里能否用普通 UInt 替代寄存器？
  val pc: UInt = RegInit(resetVector.U(32.W))

  // 创建steppending用于记录未完成的单步请求
  val stepPending: Bool = RegInit(false.B)

  // E07：把地址接到 ROM，并把对应的 PC 与指令送给下游。
  io.imemAddr := pc
  io.out.bits.pc := pc
  io.out.bits.inst := io.imemInst

  // E08：生成有效信号。
  // 指令未就绪、复位、重定向时都不能交付；下游暂停不应改变“数据是否有效”。
  /*
  halt step steppending valid
  000 1
  001 1
  010 1
  011 1
  100 0
  101 1
  110 1
  111 1
  */
  val FetchStop = io.halt && !io.step && !stepPending
  io.out.valid := io.imemValid && !io.redirectValid && !reset.asBool && !FetchStop

  //step到来时，stepPending要进行记录
  when(io.step) {
    stepPending := true.B
  }

  // 后面的有效赋值优先：正常运行时忽略 step，并清除等待中的单步请求。
  when(!io.halt) {
    stepPending := false.B
  }
  // E09：补全 PC 更新。想清楚重定向、下游接收、等待之间的优先关系。
  // 即使下游暂停或 ROM 未就绪，也必须响应重定向。
  when(io.redirectValid) {
    pc := io.redirectPC
    stepPending := false.B
  }.elsewhen(io.out.fire) {
    pc := pc + 4.U
    stepPending := false.B
  }
  // 自问：没有 otherwise 时，PC 会保持、变成零，还是变成不确定值？为什么？

  // E10：仅在非复位且重定向有效时，断言硬件目标地址按 4 字节对齐。
  // 注意：此处条件的类型与前面 require 的条件类型有什么区别？
  when(!reset.asBool && io.redirectValid) {
    assert((io.redirectPC & 3.U) === 0.U, "IFU: redirectPC must be 4-byte aligned")
  }
}

/*
 * 已完成的实践题：给 IFU 增加 halt 和 step 输入。
 * 暂停时允许请求单步交付；遇到 ROM/下游等待不能丢失这一拍的请求。
 * 一次请求最多交付一条指令；重定向作废请求；复位清除状态。
 * 完整边界条件与验收时序见 exercises/IFU练习.md 第三阶段。
 * 自动化测试位于 tests/IFUSpec.test.scala 和 tests/IFUStepSpec.test.scala。
 */

// 这是在 Mac 上运行的 Scala 入口，用来生成 RTL，不是 CPU 内部的硬件逻辑。
// 先 source ~/Downloads/cpu-practice-tools/env.sh，再在项目目录执行：
// scala-cli run IFU.scala --server=false --main-class GenerateIFU
object GenerateIFU extends App {
  val outputDir = java.nio.file.Paths.get("generated", "ifu")
  java.nio.file.Files.createDirectories(outputDir)
  val rtl = ChiselStage.emitSystemVerilog(
    new IFU(),
    // 把验证层内联到同一个文件，便于直接交给 Verilator 阅读/检查。
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "-default-layer-specialization=enable"
    )
  )
  java.nio.file.Files.write(outputDir.resolve("IFU.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${outputDir.resolve("IFU.sv")}")
}
