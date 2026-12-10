//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations
//> using file IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// 接口固定以便测试；内部结构由你设计。完整契约见 exercises/EXU练习.md。
// result 是寄存器写回候选值，memAddr 是数据访存地址，两者不要混用。
class ExecutePacket extends Bundle {
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val rd = UInt(5.W)
  val result = UInt(32.W)
  val memAddr = UInt(32.W)
  val storeData = UInt(32.W)
  val regWrite = Bool()
  val memRead = Bool()
  val memWrite = Bool()
  val illegal = Bool()
  val targetMisaligned = Bool()
}

class ExecuteIO extends Bundle {
  val in = Flipped(Decoupled(new DecodePacket))
  val out = Decoupled(new ExecutePacket)
  // 来自更老指令/顶层的取消事件，不得直接接本模块自己的 redirectValid。
  val flush = Input(Bool())
  val redirectValid = Output(Bool())
  val redirectPC = Output(UInt(32.W))
}

/*
 * EXU 需求实现题：不再逐行挖空，按 exercises/EXU练习.md 自己划分组合逻辑。
 * 1. 完成现有 10 条指令的执行；立即数已由 IDU 还原。
 * 2. 区分写回结果、访存地址、store 数据、跳转目标。
 * 3. 定义所有输出，处理非法操作与跳转目标未对齐。
 * 4. 处理背压、flush、reset；只有实际交付时才能发出 redirect。
 * 本阶段无内部流水寄存器、无数据旁路，不重新解析 inst。
 * 基础实现已补全；测试和修正记录见 exercises/EXU验证结果.md。
 */
class EXU extends Module {
  val io = IO(new ExecuteIO)

  val fdecode = io.in.bits
  val result = WireDefault(0.U.asTypeOf(new ExecutePacket))
  result.pc := fdecode.pc
  result.inst := fdecode.inst
  result.rd := fdecode.rd
  val supported = fdecode.op >= DecodeOp.ADD && fdecode.op <= DecodeOp.JALR
  val illegal = fdecode.illegal || !supported
  val candidate = WireDefault(0.U(32.W))
  val addr = WireDefault(0.U(32.W))
  val taken = WireDefault(false.B)
  val target = WireDefault(0.U(32.W))
  switch(fdecode.op){
    is(DecodeOp.ADD) { candidate := fdecode.src1 + fdecode.src2 }
    is(DecodeOp.SUB) { candidate := fdecode.src1 - fdecode.src2 }
    is(DecodeOp.ADDI) { candidate := fdecode.src1 + fdecode.imm }
    is(DecodeOp.LW) { addr := fdecode.src1 + fdecode.imm }
    is(DecodeOp.SW) { addr := fdecode.src1 + fdecode.imm }
    is(DecodeOp.BEQ) { taken := fdecode.src1 === fdecode.src2; target := fdecode.pc + fdecode.imm }
    is(DecodeOp.LUI) { candidate := fdecode.imm }
    is(DecodeOp.AUIPC) { candidate := fdecode.pc + fdecode.imm }
    is(DecodeOp.JAL) { candidate := fdecode.pc + 4.U; taken := true.B; target := fdecode.pc + fdecode.imm }
    is(DecodeOp.JALR) {
      candidate := fdecode.pc + 4.U
      taken := true.B
      val sum = Wire(UInt(32.W))
      sum := fdecode.src1 + fdecode.imm
      target := Cat(sum(31, 1), 0.U(1.W))
    }
  }
  // 只有实际跳转才检查目标对齐；BEQ 不成立时不能报告候选目标的错误。
  val misaligned = !illegal && taken && (target(1, 0) =/= 0.U)
  val fault = illegal || misaligned
  result.illegal := illegal
  result.targetMisaligned := misaligned

  // 按练习约定再检查操作能力：输入控制可以关闭操作，但不能开启不属于该 op 的操作。
  val canWrite = fdecode.op === DecodeOp.ADD || fdecode.op === DecodeOp.SUB ||
    fdecode.op === DecodeOp.ADDI || fdecode.op === DecodeOp.LW ||
    fdecode.op === DecodeOp.LUI || fdecode.op === DecodeOp.AUIPC ||
    fdecode.op === DecodeOp.JAL || fdecode.op === DecodeOp.JALR
  when(!fault) {
    result.result := candidate
    result.memAddr := addr
    result.storeData := Mux(fdecode.op === DecodeOp.SW, fdecode.src2, 0.U)
    result.regWrite := canWrite && fdecode.regWrite && (fdecode.rd =/= 0.U)
    result.memRead := (fdecode.op === DecodeOp.LW) && fdecode.memRead
    result.memWrite := (fdecode.op === DecodeOp.SW) && fdecode.memWrite
  }
  // 故障时保留 WireDefault 的零值；pc/inst/rd 与故障标记仍随有效包送往后级。
  io.out.bits := result
  io.out.valid := io.in.valid && !io.flush && !reset.asBool
  io.in.ready := io.out.ready && !io.flush && !reset.asBool
  // taken 只表示跳转条件成立；必须等结果被接收，且无故障，才能通知 IFU。
  // flush/reset 会通过 out.valid 屏蔽 fire；故障则不应屏蔽异常包的交付。
  io.redirectValid := io.out.fire && taken && !fault
  io.redirectPC := Mux(io.redirectValid, target, 0.U)
}

object GenerateEXU extends App {
  val dir = java.nio.file.Paths.get("generated", "exu")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new EXU(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("EXU.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("EXU.sv")}")
}
