//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

class PipeRegSpec extends AnyFunSuite with ChiselSim {
  test("空槽接收、满槽保持、同沿替换，以及 flush 和 reset 的优先级") {
    simulate(new PipeReg(UInt(8.W))) { dut =>
      val in = dut.io.in
      val out = dut.io.out
      dut.io.flush.poke(false.B)
      out.ready.poke(false.B)
      in.valid.poke(true.B)
      in.bits.poke(5.U)
      in.ready.expect(true.B)
      out.valid.expect(false.B)
      dut.clock.step()

      in.bits.poke(8.U)
      for (_ <- 0 until 3) {
        in.ready.expect(false.B)
        out.valid.expect(true.B)
        out.bits.expect(5.U)
        dut.clock.step()
      }

      out.ready.poke(true.B)
      in.ready.expect(true.B)
      out.bits.expect(5.U)
      dut.clock.step()
      in.valid.poke(false.B)
      out.valid.expect(true.B)
      out.bits.expect(8.U)
      dut.clock.step()
      out.valid.expect(false.B)

      // 对满槽同时施加清除、有效输入和下游 ready，沿前应屏蔽两个握手，沿后应为空。
      for (useReset <- Seq(false, true)) {
        def clear(value: Boolean): Unit =
          if (useReset) dut.reset.poke(value.B) else dut.io.flush.poke(value.B)
        in.valid.poke(true.B)
        in.bits.poke(9.U)
        dut.clock.step()
        out.valid.expect(true.B)
        in.bits.poke(10.U)
        clear(true)
        in.ready.expect(false.B)
        out.valid.expect(false.B)
        dut.clock.step()
        clear(false)
        in.valid.poke(false.B)
        out.valid.expect(false.B)
        in.ready.expect(true.B)
      }
    }
  }
}
