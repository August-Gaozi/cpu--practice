//> using file EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// 原题版本：输入先进入结果寄存器，下一周期才能输出，没有空缓存直通。
// 对比说明见 exercises/EXU缓存对比.md；直通版本见 EXUFlowThrough.scala。
class EXUBuffered extends Module {
  val io = IO(new ExecuteIO)
  val core = Module(new EXU)

  // full 替代原来的 count：false 表示空，true 表示保存着一条有效结果。
  // 必须用寄存器跨拍记忆；value 保存整个 ExecutePacket，不只是 32 位计算结果。
  val full = RegInit(false.B)
  val value = RegInit(0.U.asTypeOf(new ExecutePacket))
  val savedRedirect = RegInit(false.B)
  val savedTarget = RegInit(0.U(32.W))

  // 输出由缓存状态决定，不依赖上游此刻有没有下一条指令。
  io.out.bits := value
  io.out.valid := full && !io.flush && !reset.asBool
  io.redirectValid := io.out.fire && savedRedirect
  io.redirectPC := Mux(io.redirectValid, savedTarget, 0.U)

  // 空时可接收；满时只有旧普通结果即将交付，才允许接收新结果替换。
  // 缓存里的旧跳转一旦交付，会冲刷年轻指令，所以不能同时收下新输入。
  val canAccept = !full || (io.out.ready && !savedRedirect)
  core.io.in <> io.in
  core.io.flush := io.flush
  core.io.out.ready := canAccept
  // core 的 in.ready 还会检查 flush/reset，经上面的连接返回给外部 io.in.ready。

  // when 描述硬件条件，不是 while 等待循环；寄存器在时钟沿更新。
  when(io.flush) {
    full := false.B
    savedRedirect := false.B
  }.otherwise {
    when(io.out.fire) {
      // 旧结果真的被接收后，才释放空位。
      full := false.B
      savedRedirect := false.B
    }
    when(core.io.out.fire) {
      // 新结果真的进入缓存后，才保存数据并占用空位。
      // 此赋值在后：同拍交付 A、接收 B 时，以保存 B 为准，full 仍为 true。
      full := true.B
      value := core.io.out.bits
      // core 的 redirect 表示本条被内部缓存接收；这里只保存，暂不对外发出。
      savedRedirect := core.io.redirectValid
      savedTarget := core.io.redirectPC
    }
  }
  // 没有交付事件就保持状态；RegInit 在复位时清空 full。
}

object GenerateEXUBuffered extends App {
  val dir = java.nio.file.Paths.get("generated", "exu-buffered")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new EXUBuffered(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("EXUBuffered.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("EXUBuffered.sv")}")
}
