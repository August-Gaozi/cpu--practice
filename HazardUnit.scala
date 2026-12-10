//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations

import chisel3._

class HazardUnit extends Module {
    val io = IO(new Bundle {
        val inValid = Input(Bool())
        val rs1 = Input(UInt(5.W))
        val usesRs1 = Input(Bool())
        val rs2 = Input(UInt(5.W))
        val usesRs2 = Input(Bool())

        val exPending = Input(Bool())
        val exRd = Input(UInt(5.W))
        
        val memPending = Input(Bool())
        val memRd= Input(UInt(5.W))

        val wbPending = Input(Bool())
        val wbRd = Input(UInt(5.W))

        val stallID = Output(Bool())
    })

    val hit1 = io.inValid && io.usesRs1 && ((io.rs1 === io.exRd && io.exPending) || (io.rs1 === io.memRd && io.memPending) || (io.rs1 === io.wbRd && io.wbPending))
    val hit2 = io.inValid && io.usesRs2 && ((io.rs2 === io.exRd && io.exPending) || (io.rs2 === io.memRd && io.memPending) || (io.rs2 === io.wbRd && io.wbPending))
    io.stallID := hit1 || hit2
}
