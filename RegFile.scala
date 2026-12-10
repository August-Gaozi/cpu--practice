//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations
//> using file exercises/dff/GateDFF.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

class RegFileIO extends Bundle {
  // IDU 给出两路源寄存器编号，组合读口各自返回对应的 32 位值。
  val rs1Addr = Input(UInt(5.W))
  val rs2Addr = Input(UInt(5.W))
  val rs1Data = Output(UInt(32.W))
  val rs2Data = Output(UInt(32.W))
  // WB 在实际写回的那拍给出写使能、目的寄存器编号和写入值。
  val wen = Input(Bool())
  val waddr = Input(UInt(5.W))
  val wdata = Input(UInt(32.W))
}

// Reg32 练习：在这里定义 class Reg32 extends Module。建议接口为 d、q 各 32 位，wen 一位。
// 上方的 using file 已引入你写的 GateDFF。在 Reg32 内，Module(new GateDFF) 创建一个独立的位单元。
// 一个字需要 32 个独立实例，每个实例的 io.d 接输入字的对应位，io.wen 共用字写使能。
// 子模块的 clock 和 reset 由 Module 自动连接；把各个 io.q 按位序拼回输出字。
// 自检：写入 0x80000001，沿后只有 q(31) 和 q(0) 为 1；再试写 0x00000002，确认位序。
class Reg32 extends Module {
  val io = IO(new Bundle {
    val wen = Input(Bool())
    val d = Input(UInt(32.W))
    val q = Output(UInt(32.W))
  })
  
  val dffs = Seq.fill(32)(Module(new GateDFF))
  for(i <- dffs.indices){
    dffs(i).io.d := io.d(i)
    dffs(i).io.wen := io.wen
  }

  io.q := VecInit(dffs.map(_.io.q)).asUInt

}
// 第三步：在下面的 RegFile 中组合 31 个 Reg32，分别保存 x1～x31，x0 恒读为零。
// 顶层负责连接 IDU 读口和 WB 写口。分支冲刷时保留已经写回的寄存器值。
// 接口要求与参考答案见 exercises/WB练习.md，行为测试见 tests-regfile/RegFileSpec.test.scala。
class RegFile extends Module {
  val io = IO(new RegFileIO)

  // 写口按 waddr 译码：wen 有效时，仅选中的非零寄存器在上升沿保存 wdata。
  // 各字可共用 wdata。比如写 x3 时，只有 x3 的 Reg32 收到写使能，x4 应保持。
  // 两个读口分别选择数据。复位当拍或读 x0 时输出零；其余情况下，
  // 若本读口命中本拍有效写入，就直接输出 wdata，否则输出选中字的 q。
  // 自检：x3 原来是 2，本拍写 9 并读 x3。沿前读口因旁路看到 9，字内仍存 2；
  // 沿后关掉 wen，读口仍应看到 9，此时数据来自 Reg32。
  val regs = Seq.fill(31)(Module(new Reg32))
  for (i <- regs.indices) {
    regs(i).io.d := io.wdata
    regs(i).io.wen := io.wen && (io.waddr === (i + 1).U)
  }

  val stored = VecInit(regs.map(_.io.q))
  io.rs1Data := Mux(reset.asBool || (io.rs1Addr === 0.U), 0.U,
    Mux(io.wen && (io.rs1Addr === io.waddr), io.wdata, stored(io.rs1Addr - 1.U)))
  io.rs2Data := Mux(reset.asBool || (io.rs2Addr === 0.U), 0.U,
    Mux(io.wen && (io.rs2Addr === io.waddr), io.wdata, stored(io.rs2Addr - 1.U)))
}

object GenerateRegFile extends App {
  val dir = java.nio.file.Paths.get("generated", "regfile")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new RegFile(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("RegFile.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("RegFile.sv")}")
}
