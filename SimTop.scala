//> using file CPU.scala InstructionROM.scala SimMemory.scala
//> using file WB.scala RegFile.scala MEM.scala EXU.scala IDU.scala IFU.scala PipeReg.scala HazardUnit.scala exercises/dff/GateDFF.scala

import chisel3._
import chisel3.util.Decoupled

class SimTop extends Module {
    val io = IO(new Bundle {
        val commit = Decoupled(new CommitPacket)
    })

    val cpu = Module(new CPU)
    val iROM = Module(new InstructionROM)
    val RAM = Module(new SimMemory)

    iROM.io.imemAddr := cpu.io.imemAddr
    cpu.io.imemValid := iROM.io.imemValid
    cpu.io.imemInst := iROM.io.imemInst

    io.commit <> cpu.io.commit

    // CPU 向数据 RAM 发送访存请求，RAM 把读数据或写响应送回 CPU。
    cpu.io.dmemReq <> RAM.io.req
    cpu.io.dmemResp <> RAM.io.resp
}
