//> using file MEM.scala EXU.scala IDU.scala IFU.scala

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage

// 进阶实践：在同一周期接受内存请求和响应，仍然保存响应并在下一拍输出。
// 保留基础 MEM；只需复用接口和思路，不建议把 MEM 直接包一层就尝试加速。
// 与 EXU 空缓存直通不同：这里优化 req/resp 握手，不要求 in -> out 同拍直通。
// 其余错误处理、flush 排空、背压、reset 契约与基础题一致。
class MEMFast extends Module {
  val io = IO(new MemoryIO)
  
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

  // 四种握手各自由当前进度决定，不依赖上游是否还有下一条指令。
  io.in.ready := (state === 0.U) && !io.flush && active
  io.req.valid := (state === 1.U) && !io.flush && active
  io.resp.ready := ((state === 2.U) && active) || ((state === 1.U) && io.req.fire && active)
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
        when(io.resp.fire){
          state := 3.U
          Res := io.resp.bits
        }.otherwise{
          state := 2.U
        }
        // state := 2.U // 离开发送状态后 req.valid 降低，防止重复发送 SW。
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

object GenerateMEMFast extends App {
  val dir = java.nio.file.Paths.get("generated", "mem-fast")
  java.nio.file.Files.createDirectories(dir)
  val rtl = ChiselStage.emitSystemVerilog(new MEMFast(), firtoolOpts = Array(
    "-disable-all-randomization", "-strip-debug-info", "-default-layer-specialization=enable"
  ))
  java.nio.file.Files.write(dir.resolve("MEMFast.sv"), rtl.getBytes("UTF-8"))
  println(s"已生成：${dir.resolve("MEMFast.sv")}")
}
