//> using file WB.scala RegFile.scala MEM.scala EXU.scala IDU.scala IFU.scala PipeReg.scala HazardUnit.scala exercises/dff/GateDFF.scala

import chisel3._
import chisel3.util.Decoupled

class CPU extends Module {
    val io = IO(new Bundle {
        // 组合指令 ROM 返回当前 imemAddr 对应的指令。
        val imemAddr = Output(UInt(32.W))
        val imemInst = Input(UInt(32.W))
        val imemValid = Input(Bool())

        val dmemReq = Decoupled(new MemoryRequest)
        val dmemResp = Flipped(Decoupled(new MemoryResponse))
        val commit = Decoupled(new CommitPacket)
    })

    val ifu = Module(new IFU)
    val idu = Module(new IDU)
    val exu = Module(new EXU)
    val mem = Module(new MEM)
    val wb = Module(new WB)
    val regfile = Module(new RegFile)

    val rifid = Module(new PipeReg(new FetchPacket))
    val ridexe = Module(new PipeReg(new DecodePacket))
    val rmemwb = Module(new PipeReg(new MemoryPacket))

    val hu = Module(new HazardUnit)
    hu.io.inValid := idu.io.out.valid
    hu.io.rs1 := idu.io.out.bits.rs1
    hu.io.usesRs1 := idu.io.out.bits.usesRs1
    hu.io.rs2 := idu.io.out.bits.rs2
    hu.io.usesRs2 := idu.io.out.bits.usesRs2
    hu.io.exPending := exu.io.out.valid && exu.io.out.bits.regWrite
    hu.io.exRd := exu.io.out.bits.rd
    hu.io.memPending := mem.pendingWrite
    hu.io.memRd := mem.pendingRd
    // WB 交付的当拍，IDU 可以从 WB 旁路取得新值。
    hu.io.wbPending := wb.io.out.valid && wb.io.out.bits.regWrite && !wb.io.wbValid
    hu.io.wbRd := wb.io.out.bits.rd

    rifid.io.in <> ifu.io.out
    idu.io.in <> rifid.io.out
    ridexe.io.in.bits := idu.io.out.bits
    ridexe.io.in.valid := idu.io.out.valid && !hu.io.stallID
    idu.io.out.ready := ridexe.io.in.ready && !hu.io.stallID
    exu.io.in <> ridexe.io.out
    mem.io.in <> exu.io.out  // 基础 MEM 在 in.fire 的沿上保存 ExecutePacket。
    rmemwb.io.in <> mem.io.out
    wb.io.in <> rmemwb.io.out

    // MEM 给出有效故障包时，当拍就挡住年轻指令，即使 WB 还在等待。
    val memResult = mem.io.out.bits
    val faultNow = mem.io.out.valid && (memResult.illegal || memResult.targetMisaligned ||
        memResult.addrMisaligned || memResult.accessFault)
    val halted = RegInit(false.B)
    when(faultNow) { halted := true.B }
    val stopFront = faultNow || halted

    io.imemAddr := ifu.io.imemAddr
    ifu.io.imemInst := io.imemInst
    ifu.io.imemValid := io.imemValid
    ifu.io.halt := stopFront
    ifu.io.step := false.B
    io.dmemReq <> mem.io.req
    mem.io.resp <> io.dmemResp
    io.commit <> wb.io.out

    // 正常跳转只冲刷 IF/ID。更老的 MEM 故障还要撤销 ID/EX 中的指令。
    ifu.io.redirectValid := exu.io.redirectValid
    ifu.io.redirectPC := exu.io.redirectPC
    rifid.io.flush := exu.io.redirectValid || stopFront
    idu.io.flush := stopFront

    ridexe.io.flush := stopFront
    exu.io.flush := stopFront
    // MEM/WB 和 WB 继续交付老指令及故障包。
    mem.io.flush := false.B
    rmemwb.io.flush := false.B
    wb.io.flush := false.B

    regfile.io.rs1Addr := idu.io.rs1Addr
    regfile.io.rs2Addr := idu.io.rs2Addr
    idu.io.rs1Data := regfile.io.rs1Data
    idu.io.rs2Data := regfile.io.rs2Data
    regfile.io.wen := wb.io.rfWen
    regfile.io.wdata := wb.io.rfWdata
    regfile.io.waddr := wb.io.rfWaddr
    idu.io.wbValid := wb.io.wbValid
    idu.io.wbData := wb.io.wbData
    idu.io.wbRd := wb.io.wbRd
}
