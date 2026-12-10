import chisel3._
import chisel3.util.Decoupled

class PipeReg[T <: Data](gen: T) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(gen))
    val out = Decoupled(gen)
    val flush = Input(Bool())
  })

  val save = Reg(gen)
  val full = RegInit(false.B)

  val active = !reset.asBool && !io.flush
  io.in.ready := active && (!full || io.out.ready)
  io.out.valid := active && full
  io.out.bits := save

  // 同拍送出旧包、接收新包时，沿后保存新包并保持满槽。
  when(io.in.fire) {
    save := io.in.bits
    full := true.B
  }.elsewhen(io.out.fire || io.flush) {
    full := false.B
  }
}
