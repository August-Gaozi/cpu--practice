//> using file EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// MEM 是访存控制器，数据 RAM 是外部模块。方向均以 MEM 为参照。
// 本题只支持当前 IDU/EXU 已实现的 LW、SW；完整契约见 exercises/MEM练习.md。
class MemoryRequest extends Bundle {
  val addr = UInt(32.W)   // 字节地址，LW/SW 必须四字节对齐，不能擅自清除低位。
  val write = Bool()      // false：读；true：写。请求仅在 req.fire 时被接受。
  val wdata = UInt(32.W)  // SW 的 storeData；读请求固定为 0。
  val wmask = UInt(4.W)   // 每位对应一个字节：SW 为 1111；读请求为 0000。
}

class MemoryResponse extends Bundle {
  val rdata = UInt(32.W)  // LW 的加载数据；SW 响应不使用此字段。
  val error = Bool()      // 本次访问失败，读写请求都必须有且仅有一个响应。
}

// 统一写回候选包：WB 后续不用再区分 ALU 结果与 LW 返回值。
class MemoryPacket extends Bundle {
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val rd = UInt(5.W)
  val result = UInt(32.W)
  val regWrite = Bool()
  val illegal = Bool()
  val targetMisaligned = Bool() // 来自 EXU 的跳转目标异常。
  val addrMisaligned = Bool()   // MEM 检测的数据访问地址异常。
  val accessFault = Bool()      // 外部内存响应 error；与地址未对齐不同。
}

class MemoryIO extends Bundle {
  val in = Flipped(Decoupled(new ExecutePacket))
  val out = Decoupled(new MemoryPacket)
  val req = Decoupled(new MemoryRequest)
  val resp = Flipped(Decoupled(new MemoryResponse))
  // 来自更老指令/外部控制的取消。不能用较年轻 EXU 的分支跳转冲刷本级。
  val flush = Input(Bool())
}


class MEM extends Module {
  val io = IO(new MemoryIO)
  val pendingWrite = IO(Output(Bool()))
  val pendingRd = IO(Output(UInt(5.W)))

  // 保留你的四状态：0 空闲，1 发请求，2 等响应，3 等下游接收结果。
  val state = RegInit(0.U(4.W))
  val fexu = RegInit(0.U.asTypeOf(new ExecutePacket))
  val Res = RegInit(0.U.asTypeOf(new MemoryResponse))
  // 请求已被内存接受后遇到 flush，必须记住取消，直到旧响应被排空。
  val killed = RegInit(false.B)
  val active = !reset.asBool

  val memwrite = fexu.memWrite
  val memread = fexu.memRead
  val isMem = memread || memwrite
  val addr = fexu.memAddr
  val illegal = fexu.illegal || (memread && memwrite)
  // 非访存不检查数据地址；已有非法/跳转异常时，不再追加地址未对齐标记。
  val addrmis = !illegal && !fexu.targetMisaligned && isMem && (addr(1, 0) =/= 0.U)
  val localFault = illegal || fexu.targetMisaligned || addrmis
  // 只有真正执行过的访存才使用响应错误，不能污染后续非访存或本地异常包。
  val accessFault = isMem && !localFault && Res.error
  val fault = localFault || accessFault

  // 请求字段一直有驱动；只有 req.valid && req.ready 时才算发出请求。
  val Req = WireDefault(0.U.asTypeOf(new MemoryRequest))
  Req.addr := addr
  Req.wdata := Mux(memwrite, fexu.storeData, 0.U)
  Req.write := memwrite
  Req.wmask := Mux(memwrite, "b1111".U, 0.U)
  io.req.bits := Req

  // 保留 WBP 为组合组包：状态 3 中 fexu、Res 都不再更新，所以输出自然保持。
  val WBP = WireDefault(0.U.asTypeOf(new MemoryPacket))
  WBP.pc := fexu.pc
  WBP.inst := fexu.inst
  WBP.rd := fexu.rd
  WBP.illegal := illegal
  WBP.addrMisaligned := addrmis
  WBP.targetMisaligned := fexu.targetMisaligned
  WBP.accessFault := accessFault
  when(!fault) {
    // SW 为 0；LW 用保存的响应；ADD/JAL 等非访存指令使用 EXU 的原结果。
    WBP.result := Mux(memwrite, 0.U, Mux(memread, Res.rdata, fexu.result))
    WBP.regWrite := fexu.regWrite && !memwrite && (fexu.rd =/= 0.U)
  }
  // 故障时 result/regWrite 保持默认零值，异常包仍会有效交付。
  io.out.bits := WBP

  // LW 在状态 1、2 还没有输出包，ID 已经需要知道它将写哪个寄存器。
  pendingWrite := (state =/= 0.U) && active && !io.flush && !killed && WBP.regWrite
  pendingRd := fexu.rd

  // 四种握手各自由当前进度决定，不依赖上游是否还有下一条指令。
  io.in.ready := (state === 0.U) && !io.flush && active
  io.req.valid := (state === 1.U) && !io.flush && active
  io.resp.ready := (state === 2.U) && active
  io.out.valid := (state === 3.U) && !io.flush && active

  // 接收当拍，fexu 还是旧值：必须用当前输入决定新指令走访存还是直接输出。
  val input = io.in.bits
  val inputIsMem = input.memRead || input.memWrite
  val inputIllegal = input.illegal || (input.memRead && input.memWrite)
  val inputAddrMisaligned = !inputIllegal && !input.targetMisaligned && inputIsMem &&
    (input.memAddr(1, 0) =/= 0.U)
  val inputFault = inputIllegal || input.targetMisaligned || inputAddrMisaligned

  when(io.flush && (state =/= 2.U)) {
    // 空闲、请求尚未接受、结果尚未交付：可以直接取消。
    // req.valid/out.valid 已在上面屏蔽，避免 flush 当拍发生外部交付。
    state := 0.U
    killed := false.B
  }.otherwise {
    when(state === 0.U) {
      when(io.in.fire) {
        fexu := input
        // 开始新指令时清除上一笔响应，尤其不能沿用之前的 error。
        Res := 0.U.asTypeOf(new MemoryResponse)
        killed := false.B
        // 非访存和本地故障下一拍直接提供结果；正常 LW/SW 才进入发送阶段。
        state := Mux(inputIsMem && !inputFault, 1.U, 3.U)
      }
    }

    when(state === 1.U) {
      when(io.req.fire) {
        state := 2.U // 离开发送状态后 req.valid 降低，防止重复发送 SW。
      }
    }

    when(state === 2.U) {
      // flush 不关闭这里的 resp.ready：已发请求必须等待并排空旧响应。
      when(io.flush) { killed := true.B }
      when(io.resp.fire) {
        // killed 保存的是上拍状态，因此还要检查当前拍同时到来的 flush。
        when(killed || io.flush) {
          state := 0.U
          killed := false.B
        }.otherwise {
          Res := io.resp.bits
          state := 3.U
        }
      }
    }

    when(state === 3.U) {
      when(io.out.fire) { state := 0.U }
    }
  }
  // RegInit 在复位时清空寄存器；active 当拍屏蔽全部握手。
  // 本题要求内存侧同时复位、清掉旧事务，复位后不再返回旧响应。
}

object GenerateMEM extends App {
  val dir = java.nio.file.Paths.get("generated", "mem")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new MEM(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("MEM.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("MEM.sv")}")
}
