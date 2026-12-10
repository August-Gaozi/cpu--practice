//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

class CPUHazardSpec extends AnyFunSuite with ChiselSim {
  private implicit val gateSimulator: HasSimulator = HasSimulator.simulators.verilator(
    svsim.CommonCompilationSettings(),
    svsim.verilator.Backend.CompilationSettings.default.withDisabledWarnings(Seq("UNOPTFLAT"))
  )
  private val entry = BigInt("80000000", 16)

  test("提交端暂停后，ROM 中三条相依指令仍按序各写回一次") {
    simulate(new SimTop) { dut =>
      val commit = dut.io.commit
      val expected = Seq(7, 12, 19)
      var retired = 0
      var heldFirst = false
      for (cycle <- 0 until 48) {
        val ready = cycle >= 12
        commit.ready.poke(ready.B)
        if (heldFirst && retired == 0) commit.valid.expect(true.B)
        if (commit.valid.peek().litToBoolean) {
          assert(retired < expected.size, "出现多余提交")
          commit.bits.pc.expect((entry + 4 * retired).U)
          commit.bits.regWrite.expect(true.B)
          commit.bits.rd.expect((retired + 1).U)
          commit.bits.wdata.expect(expected(retired).U)
          if (ready) retired += 1 else heldFirst = true
        }
        dut.clock.step()
      }
      assert(heldFirst && retired == expected.size)
    }
  }

  test("LW 等待响应四拍，依赖它的 ADDI 使用返回值") {
    simulate(new CPU) { dut =>
      val io = dut.io
      val program = Map(entry -> 0x00002083, (entry + 4) -> 0x00508113)
      val expected = Seq(7, 12)
      var responseCycle = Option.empty[Int]
      var retired = 0
      io.commit.ready.poke(true.B)
      io.dmemReq.ready.poke(true.B)
      io.dmemResp.bits.rdata.poke(7.U)
      io.dmemResp.bits.error.poke(false.B)

      for (cycle <- 0 until 48) {
        val inst = program.get(io.imemAddr.peek().litValue)
        io.imemValid.poke(inst.isDefined.B)
        io.imemInst.poke(inst.getOrElse(0).U)
        val responding = responseCycle.contains(cycle)
        io.dmemResp.valid.poke(responding.B)
        if (io.dmemReq.valid.peek().litToBoolean) {
          assert(responseCycle.isEmpty, "LW 重复发送请求")
          io.dmemReq.bits.addr.expect(0.U)
          io.dmemReq.bits.write.expect(false.B)
          responseCycle = Some(cycle + 4)
        }
        if (responding) io.dmemResp.ready.expect(true.B)
        if (io.commit.valid.peek().litToBoolean) {
          assert(retired < expected.size, "出现多余提交")
          io.commit.bits.pc.expect((entry + 4 * retired).U)
          io.commit.bits.regWrite.expect(true.B)
          io.commit.bits.rd.expect((retired + 1).U)
          io.commit.bits.wdata.expect(expected(retired).U)
          retired += 1
        }
        dut.clock.step()
      }
      assert(responseCycle.isDefined && retired == expected.size)
    }
  }
}
