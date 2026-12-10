//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations
//> using resourceDir rtl

import chisel3._
import _root_.circt.stage.ChiselStage

// 两个交叉 NOR 门的实现由你写在 rtl/NorSR.sv，Chisel 通过这四个引脚连接它。
class NorSR extends ExtModule {
  val s = IO(Input(Bool()))
  val r = IO(Input(Bool()))
  val q = IO(Output(Bool()))
  val qb = IO(Output(Bool()))
  addResource("/NorSR.sv")
}

// 练习 2：en=1 时 q 跟随 d；en=0 时通过 SR 的反馈保持 q。
class GateDLatch extends RawModule {
  val d = IO(Input(Bool()))
  val en = IO(Input(Bool()))
  val q = IO(Output(Bool()))
  val sr = Module(new NorSR)

  // 接 sr.s、sr.r 和 q。
  sr.s := d && en
  sr.r := !d && en
  q := sr.q
}

// 练习 3：用两个 D 锁存器组成上升沿 DFF，输入端增加同步复位和写使能。
class GateDFF extends Module {
  val io = IO(new Bundle {
    val d = Input(Bool())
    val wen = Input(Bool())
    val q = Output(Bool())
  })
  val master = Module(new GateDLatch)
  val slave = Module(new GateDLatch)

  // 接两个 en、两个 d 和 io.q。失能时用已经保存的 Q 作为反馈数据。
  master.d := Mux(reset.asBool, false.B, Mux(io.wen, io.d, slave.q))
  master.en := !clock.asBool
  slave.en := clock.asBool
  slave.d := master.q
  io.q := slave.q
}

object EmitGateExercise extends App {
  val top: () => RawModule = args(0) match {
    case "latch" => () => new GateDLatch
    case "dff"   => () => new GateDFF
    case name    => throw new IllegalArgumentException(s"未知练习 $name")
  }
  ChiselStage.emitSystemVerilogFile(
    top(),
    args = Array("--target-dir", args(1)),
    firtoolOpts = Array("--split-verilog", "-disable-all-randomization", "-strip-debug-info")
  )
}
