import chisel3._
import chisel3.util.Fill

class InstructionROM extends Module {
    val io = IO(new Bundle {
        val imemAddr = Input(UInt(32.W))
        val imemValid = Output(Bool())
        val imemInst = Output(UInt(32.W))
    })
    
    //不会写机器码，假设i1-i3已经存入指令
    val i1 = "h00700093".U(32.W)
    val i2 = "h00508113".U(32.W)
    val i3 = "h001101b3".U(32.W)

    val hit1 = io.imemAddr === "h80000000".U
    val hit2 = io.imemAddr === "h80000004".U
    val hit3 = io.imemAddr === "h80000008".U 

    io.imemValid := hit1 | hit2 | hit3 // imemAddr属于合理地址范围且地址存了指令
    io.imemInst := (i1 & Fill(32, hit1)) | (i2 & Fill(32, hit2)) | (i3 & Fill(32, hit3))
}
