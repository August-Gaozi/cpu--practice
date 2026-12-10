//> using file MEM.scala EXU.scala IDU.scala IFU.scala RegFile.scala exercises/dff/GateDFF.scala

import chisel3._
import chisel3.util._
import os.write

class SimMemory extends Module {
  // 练习：用四个 Reg32 保存从 0x1000 开始的四个字，第 0 号字也可以写入。
  // 先定义接口：从 MEM 接收 MemoryRequest，向 MEM 返回 MemoryResponse。
  // 每次 req.fire 对应一次响应。下游暂停时，保持响应直到 resp.fire。
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new MemoryRequest))
    val resp = Decoupled(new MemoryResponse)
  })

  val words = Reg(Vec(4, UInt(32.W)))
  val addr = io.req.bits.addr
  val range = addr >= 0x1000.U && addr <= 0x100F.U
  val aligned = addr(1,0) === 0.U
  val offset = addr - 0x1000.U
  val wid = offset>>2

  val error = !aligned || !range
  val req = io.req.bits
  val mask32 = Cat((3 to 0 by -1).map(i => Fill(8,req.wmask(i))))
  val merge = words(wid) & ~mask32 | req.wdata & mask32

  // 槽空时接一笔请求；保存读数和错误标志，直到 MEM 接收响应。
  val respPending = RegInit(false.B)
  val savedResp = Reg(new MemoryResponse)
  io.req.ready := !reset.asBool && !respPending
  io.resp.valid := !reset.asBool && respPending
  io.resp.bits := savedResp

  when(io.req.fire) {
    savedResp.error := error
    savedResp.rdata := Mux(!error && !req.write, words(wid) & ~mask32, 0.U)
    respPending := true.B
    when(!error && req.write) {
      words(wid) := merge
    }
  }.elsewhen(io.resp.fire) {
    respPending := false.B
  }
}
