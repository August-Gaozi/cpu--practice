//> using file MEM.scala EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// WB 输出的是一次完成/故障事件的候选包，不再送给下一条执行流水级。
// out.fire 才表示事件被接受；regWrite 是包的属性，不能直接作为寄存器写使能。
class CommitPacket extends Bundle {
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val rd = UInt(5.W)      // 保留原始 rd，即使本条不写回或发生故障。
  val wdata = UInt(32.W) // 可以写寄存器时为 MemoryPacket.result，否则为 0。
  val regWrite = Bool()  // 排除 x0 和故障后的写回资格，尚未结合 fire。
  val illegal = Bool()
  val targetMisaligned = Bool()
  val addrMisaligned = Bool()
  val accessFault = Bool()
}

class WritebackIO extends Bundle {
  val in = Flipped(Decoupled(new MemoryPacket))
  val out = Decoupled(new CommitPacket)
  // 外部取消当前未提交项。普通 EXU 分支不能冲刷更老的 WB。
  val flush = Input(Bool())

  // 给寄存器堆的真实写口：只在实际交付、无故障、允许写非 x0 时使能。
  val rfWen = Output(Bool())
  val rfWaddr = Output(UInt(5.W))
  val rfWdata = Output(UInt(32.W))

  // 给现有 IDU 的 WB -> ID 旁路；和真实写口对应，不在 WB 中比较源地址。
  val wbValid = Output(Bool())
  val wbRd = Output(UInt(5.W))
  val wbData = Output(UInt(32.W))

  // 正常完成包含 store/branch/写 x0；故障交付单独报告，不计为正常退休。
  val retireValid = Output(Bool())
  val trapValid = Output(Bool())
}

// 基础 WB 已基于你的草稿补全，修改与测试记录见 exercises/WB验证结果.md。
// W01～W06、解释题、折叠参考答案见 exercises/WB练习.md。
// 组合 WB：不保存指令，不包含寄存器堆，不再选择 ALU/load/PC+4。
// MEM/WB 寄存器、完整异常控制和顶层连接由后续阶段安排。
class WB extends Module {
  val io = IO(new WritebackIO)

  val fmem = io.in.bits
  val active = !reset.asBool && !io.flush

  val fault = fmem.illegal || fmem.accessFault || fmem.targetMisaligned || fmem.addrMisaligned
  // 写回资格是指令属性，不包含 valid/ready；暂停时仍可能具备写回资格。
  val canWrite = !fault && fmem.regWrite && (fmem.rd =/= 0.U)

  // 保留你的组合握手：没有缓存，因此 in.fire 与 out.fire 在同一拍成立。
  // flush/reset 关闭交付；out.ready=false 时仍可展示有效的候选包。
  io.in.ready := io.out.ready && active
  io.out.valid := io.in.valid && active

  // MemoryPacket.result 与 CommitPacket.wdata 名称不同，逐字段生成提交包。
  val commit = WireDefault(0.U.asTypeOf(new CommitPacket))
  commit.pc := fmem.pc
  commit.inst := fmem.inst
  commit.rd := fmem.rd
  commit.wdata := Mux(canWrite, fmem.result, 0.U)
  commit.regWrite := canWrite
  commit.illegal := fmem.illegal
  commit.targetMisaligned := fmem.targetMisaligned
  commit.addrMisaligned := fmem.addrMisaligned
  commit.accessFault := fmem.accessFault
  io.out.bits := commit

  // fire 是当拍组合条件，不是交付之后再延迟一拍。寄存器堆在交付沿采样写口。
  val writeEvent = io.in.fire && canWrite
  io.rfWen := writeEvent
  // 无写使能时地址/数据归零是本题接口约定；是否真正写入由 rfWen 控制。
  io.rfWaddr := Mux(writeEvent, fmem.rd, 0.U)
  io.rfWdata := Mux(writeEvent, fmem.result, 0.U)

  // 旁路报告本拍实际写回，源寄存器编号的比较仍由 IDU 负责。
  io.wbValid := io.rfWen
  io.wbRd := io.rfWaddr
  io.wbData := io.rfWdata

  // 正常 SW/BEQ/写 x0 也能退休；无交付时两个事件都必须为 false。
  io.retireValid := io.out.fire && !fault
  io.trapValid := io.out.fire && fault
}

object GenerateWB extends App {
  val dir = java.nio.file.Paths.get("generated", "wb")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new WB(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("WB.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("WB.sv")}")
}
