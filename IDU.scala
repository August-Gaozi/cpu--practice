//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations
//> using file IFU.scala

/*
 * IDU 学习练习：完成 D01～D13，细节和折叠答案见 exercises/IDU练习.md。
 * 本例支持 10 条 RV32I 指令，其他编码输出 illegal=true；不宣称完整 RV32I。
 * 这是组合译码器：不包含寄存器堆、IF/ID 或 ID/EX 寄存器。
 * 顶层提供寄存器读数据，接收解码结果，并在 flush 时冲刷已有流水项。
 * 上面的 using file 让 Scala CLI 加入 IFU.scala，复用其中的 FetchPacket。
 */

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// op 是给后续 EXU/MEM/WB 使用的内部操作编号，不是 RISC-V 指令编码。
object DecodeOp {
  val INVALID = 0.U(4.W)
  val ADD = 1.U(4.W)
  val SUB = 2.U(4.W)
  val ADDI = 3.U(4.W)
  val LW = 4.U(4.W)
  val SW = 5.U(4.W)
  val BEQ = 6.U(4.W)
  val LUI = 7.U(4.W)
  val AUIPC = 8.U(4.W)
  val JAL = 9.U(4.W)
  val JALR = 10.U(4.W)
}

class DecodePacket extends Bundle {
  // D01：补全指令数据与寄存器编号的类型；其他控制字段已给出。
  val pc = UInt(32.W)
  val inst: UInt = UInt(32.W)
  val rs1: UInt = UInt(5.W)
  val rs2: UInt = UInt(5.W)
  val rd: UInt = UInt(5.W)
  val src1 = UInt(32.W)
  val src2 = UInt(32.W)
  val imm = UInt(32.W)
  val op = UInt(4.W) //为什么是4位的？因为这里的op是指DecodeOp
  val usesRs1 = Bool()
  val usesRs2 = Bool()
  val regWrite = Bool()
  val memRead = Bool()
  val memWrite = Bool()
  val illegal = Bool()
}

class IDU extends Module {
  val io = IO(new Bundle {
  // D02：定义输入/输出握手接口；从 IF/ID 接收指令，向 ID/EX 发送结果。
    val in: DecoupledIO[FetchPacket] = Flipped(Decoupled(new FetchPacket))
    val out: DecoupledIO[DecodePacket] = Decoupled(new DecodePacket)
    val flush = Input(Bool())
    val rs1Addr = Output(UInt(5.W))
    val rs2Addr = Output(UInt(5.W))
    val rs1Data = Input(UInt(32.W))
    val rs2Data = Input(UInt(32.W))
    val wbValid = Input(Bool())
    val wbRd = Input(UInt(5.W))
    val wbData = Input(UInt(32.W))
  })
  val inst = io.in.bits.inst
  // D03：拆出指令字段；具体位段见题目中的编码表。
  val opcode = inst(6,0)
  val rd = inst(11,7)
  val funct3 = inst(14,12)
  val rs1 = inst(19,15)
  val rs2 = inst(24,20)
  val funct7 = inst(31,25)
  // D04：I 型立即数：符号扩展到 32 位。
  val immI: UInt = Cat(Fill(20,inst(31)),inst(31,20))
  // D05：S 型立即数：先拼接分散位段，再符号扩展。
  val immS: UInt = Cat(Fill(20,inst(31)),inst(31,25),inst(11,7))
  // D06：B 型立即数：注意 inst(7) 的位置和最低位补零。
  val immB: UInt = Cat(Fill(19,inst(31)),inst(31),inst(7),inst(30,25),inst(11,8),0.U(1.W))
  // D07：U 型立即数：低 12 位补零。
  val immU: UInt = Cat(inst(31,12),0.U(12.W))
  // D08：J 型立即数：注意 inst(20) 的位置和最低位补零。inst[31]、inst[19:12]、inst[20]、inst[30:21]、0，符号扩展到 32 位
  val immJ: UInt = Cat(Fill(11,inst(31)),inst(31),inst(19,12),inst(20),inst(30,21),0.U(1.W))
  // D09：准确识别这 10 条指令；不要把立即数高位错当成 funct7 约束。
  val isAdd: Bool = opcode === "h33".U && funct3 === 0.U && funct7 === 0.U
  val isSub: Bool = opcode === "h33".U && funct3 === 0.U && funct7 === "h20".U
  val isAddi: Bool = opcode === "h13".U && funct3 === 0.U
  val isLw: Bool = opcode === "h03".U && funct3 === 2.U
  val isSw: Bool = opcode === "h23".U && funct3 === 2.U
  val isBeq: Bool = opcode === "h63".U && funct3 === 0.U
  val isLui: Bool = opcode === "h37".U
  val isAuipc: Bool = opcode === "h17".U
  val isJal: Bool = opcode === "h6f".U
  val isJalr: Bool = opcode === "h67".U && funct3 === 0.U

  // WireDefault 给全部字段默认值，避免遗漏组合输出；后续赋值可覆盖默认值。
  val decoded = WireDefault(0.U.asTypeOf(new DecodePacket))
  val legal = isAdd || isSub || isAddi || isLw || isSw || isBeq || isLui || isAuipc || isJal || isJalr
  decoded.illegal := !legal
  decoded.pc := io.in.bits.pc
  decoded.inst := inst
  decoded.rs1 := rs1
  decoded.rs2 := rs2
  decoded.rd := rd
  io.rs1Addr := rs1
  io.rs2Addr := rs2
  // D10：为各指令选内部 op 和立即数；R 型及非法指令的 imm 保持 0。
  when(isAdd) { decoded.op := DecodeOp.ADD } // 已给出一个例子。
  // 在这里补全剩余 9 条指令的选择逻辑。
  when(isSub) ( decoded.op := DecodeOp.SUB)
  when(isAddi){ decoded.op := DecodeOp.ADDI; decoded.imm := immI}
  when(isLw){decoded.op := DecodeOp.LW; decoded.imm := immI}
  when(isSw){decoded.op := DecodeOp.SW; decoded.imm := immS}
  when(isBeq){decoded.op := DecodeOp.BEQ; decoded.imm := immB}
  when(isLui){decoded.op := DecodeOp.LUI; decoded.imm := immU}
  when(isAuipc){decoded.op := DecodeOp.AUIPC; decoded.imm := immU}
  when(isJal){decoded.op := DecodeOp.JAL; decoded.imm := immJ}
  when(isJalr){decoded.op := DecodeOp.JALR; decoded.imm := immI}
  // D11：生成操作数使用和写回/访存控制。写 x0 时不写寄存器，但 load 仍需访存。
  decoded.usesRs1 := isAdd || isSub || isAddi || isLw || isSw || isBeq || isJalr
  decoded.usesRs2 := isAdd || isSub || isSw || isBeq
  decoded.regWrite := (isAdd || isSub || isAddi || isLw || isLui || isAuipc || isJal || isJalr) && rd =/= 0.U
  decoded.memRead := isLw
  decoded.memWrite := isSw
  // D12：未使用的源操作数以及 x0 都输出 0，其余选外部寄存器读数据。
  val hit1 = io.wbValid && io.wbRd =/= 0.U && io.wbRd === rs1
  val hit2 = io.wbValid && io.wbRd =/= 0.U && io.wbRd === rs2
  val read1 = Mux(hit1, io.wbData, io.rs1Data)
  val read2 = Mux(hit2, io.wbData, io.rs2Data)
  decoded.src1 := Mux(decoded.usesRs1 && rs1 =/= 0.U, read1, 0.U)
  decoded.src2 := Mux(decoded.usesRs2 && rs2 =/= 0.U, read2, 0.U)
  // D13：组合握手与冲刷；flush/复位时既不接收也不交付。非法指令仍要交给后级。
  io.out.bits := decoded
  io.out.valid := io.in.valid && !io.flush && !reset.asBool
  io.in.ready := io.out.ready && !io.flush && !reset.asBool
}

// 思考题：增加 WB -> ID 旁路，解决同拍写回与读寄存器的数据依赖。
// 新增 wbValid / wbRd / wbData，规则和折叠参考答案见练习说明。


object GenerateIDU extends App {
  val dir = java.nio.file.Paths.get("generated", "idu")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new IDU(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("IDU.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("IDU.sv")}")
}
