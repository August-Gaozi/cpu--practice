//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

class SimMemorySpec extends AnyFunSuite with ChiselSim {
  test("四个字独立存储；写掩码、错误响应、背压和复位") {
    simulate(new SimMemory) { ram =>
      val req = ram.io.req
      val resp = ram.io.resp
      val base = 0x1000
      resp.ready.poke(false.B)

      def accept(addr: Int, write: Boolean, data: BigInt = 0, mask: Int = 0): Unit = {
        req.bits.addr.poke(addr.U)
        req.bits.write.poke(write.B)
        req.bits.wdata.poke(data.U)
        req.bits.wmask.poke(mask.U)
        req.valid.poke(true.B)
        req.ready.expect(true.B)
        ram.clock.step()
        req.valid.poke(false.B)
      }

      def take(data: BigInt = 0, error: Boolean = false): Unit = {
        // 在响应暂停期间持续呈现另一笔写请求，检查应答保持且没有误写。
        req.valid.poke(true.B)
        req.bits.addr.poke(base.U)
        req.bits.write.poke(true.B)
        req.bits.wdata.poke(99.U)
        req.bits.wmask.poke(15.U)
        for (_ <- 0 until 2) {
          req.ready.expect(false.B)
          resp.valid.expect(true.B)
          resp.bits.rdata.expect(data.U)
          resp.bits.error.expect(error.B)
          ram.clock.step()
        }
        req.valid.poke(false.B)
        resp.ready.poke(true.B)
        ram.clock.step()
        resp.valid.expect(false.B)
        resp.ready.poke(false.B)
      }

      val initial = Seq(11, 0x11223344, 33, 44)
      for (i <- initial.indices) {
        accept(base + 4 * i, write = true, data = initial(i), mask = 15)
        take()
      }
      for (i <- initial.indices.reverse) {
        accept(base + 4 * i, write = false)
        take(initial(i))
      }
      accept(base + 4, write = true, data = 0xAA00, mask = 2)
      take()
      for (badAddr <- Seq(base + 5, base + 16, base - 4)) {
        accept(badAddr, write = true, data = 77, mask = 15)
        take(error = true)
        accept(badAddr, write = false)
        take(error = true)
      }
      val expected = initial.updated(1, 0x1122AA44)
      for (i <- expected.indices) {
        accept(base + 4 * i, write = false)
        take(expected(i))
      }

      accept(base, write = false)
      resp.valid.expect(true.B)
      ram.reset.poke(true.B)
      resp.valid.expect(false.B)
      req.ready.expect(false.B)
      ram.clock.step()
      ram.reset.poke(false.B)
      resp.valid.expect(false.B)
      req.ready.expect(true.B)
    }
  }
}
