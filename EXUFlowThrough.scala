//> using file EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// 你的直通思路：空时当前结果可以直接输出；下游接不走时才保存。
// 满时必须优先输出缓存里的旧结果。此版本的时序与原题不同，使用独立测试。
class EXUFlowThrough extends Module {
  val io = IO(new ExecuteIO)
  val core = Module(new EXU)

  val full = RegInit(false.B)
  val value = RegInit(0.U.asTypeOf(new ExecutePacket))
  val savedRedirect = RegInit(false.B)
  val savedTarget = RegInit(0.U(32.W))

  // 即使下游暂停，空缓存也能收一条；满时只允许普通旧结果交付后的替换。
  // 只用“缓存的旧跳转”限制替换，不能用当前直通跳转取消它自己的输入交付。
  val canAccept = !full || (io.out.ready && !savedRedirect)
  core.io.in <> io.in
  core.io.flush := io.flush
  core.io.out.ready := canAccept

  // 与 EXUBuffered 的区别一：空缓存时选择 core 的当拍结果，满时选择旧结果。
  io.out.bits := Mux(full, value, core.io.out.bits)
  io.out.valid := (full || core.io.out.valid) && !io.flush && !reset.asBool
  val selectedRedirect = Mux(full, savedRedirect, core.io.redirectValid)
  val selectedTarget = Mux(full, savedTarget, core.io.redirectPC)
  io.redirectValid := io.out.fire && selectedRedirect
  io.redirectPC := Mux(io.redirectValid, selectedTarget, 0.U)

  // 与 EXUBuffered 的区别二：刚输入的结果并非每次都要保存。
  // 满时输出的是旧 A，新 B 要存；空时若已直通交付，不能再存一份导致重复交付。
  val needSave = core.io.out.fire && (full || !io.out.fire)
  when(io.flush) {
    full := false.B
    savedRedirect := false.B
  }.otherwise {
    when(io.out.fire) {
      full := false.B
      savedRedirect := false.B
    }
    when(needSave) {
      full := true.B
      value := core.io.out.bits
      savedRedirect := core.io.redirectValid
      savedTarget := core.io.redirectPC
    }
  }
}

object GenerateEXUFlowThrough extends App {
  val dir = java.nio.file.Paths.get("generated", "exu-flow")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new EXUFlowThrough(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("EXUFlowThrough.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("EXUFlowThrough.sv")}")
}
