//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.util.Valid
import chisel3.util.experimental.BoringUtils
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 保留 SimTop 的 CPU、数据 RAM 和提交接口，由测试按 PC 提供组合 ROM 数据。
class ProgramTestTop(insertMemoryWaits: Boolean) extends SimTop {
  val fetchAddr = IO(Output(UInt(32.W)))
  val instruction = IO(Flipped(Valid(UInt(32.W))))
  fetchAddr := cpu.io.imemAddr
  cpu.io.imemValid := instruction.valid
  cpu.io.imemInst := instruction.bits

  val allowReq = IO(Input(Bool()))
  val allowResp = IO(Input(Bool()))
  if (insertMemoryWaits) {
    // 一次传输在 CPU 和 RAM 两端必须于同一个沿握手。
    RAM.io.req.valid := cpu.io.dmemReq.valid && allowReq
    cpu.io.dmemReq.ready := RAM.io.req.ready && allowReq
    cpu.io.dmemResp.valid := RAM.io.resp.valid && allowResp
    RAM.io.resp.ready := cpu.io.dmemResp.ready && allowResp
  }

  val request = IO(Valid(new MemoryRequest))
  val response = IO(Valid(new MemoryResponse))
  request.valid := RAM.io.req.fire
  request.bits := RAM.io.req.bits
  response.valid := RAM.io.resp.fire
  response.bits := RAM.io.resp.bits
  val reqWaiting = IO(Output(Bool()))
  val respWaiting = IO(Output(Bool()))
  reqWaiting := cpu.io.dmemReq.valid && !cpu.io.dmemReq.ready
  respWaiting := RAM.io.resp.valid && !RAM.io.resp.ready

  val ramWords = IO(Output(Vec(4, UInt(32.W))))
  val x5 = IO(Output(UInt(32.W)))
  val x6 = IO(Output(UInt(32.W)))
  ramWords := BoringUtils.bore(RAM.words)
  x5 := BoringUtils.bore(cpu.regfile.regs(4).io.q)
  x6 := BoringUtils.bore(cpu.regfile.regs(5).io.q)
}

class CPUProgramSpec extends AnyFunSuite with ChiselSim {
  private implicit val gateSimulator: HasSimulator = HasSimulator.simulators.verilator(
    svsim.CommonCompilationSettings(),
    svsim.verilator.Backend.CompilationSettings.default.withDisabledWarnings(Seq("UNOPTFLAT"))
  )
  private val entry = BigInt("80000000", 16)
  private val notTaken = Seq(0x000010b7, 0x01300113, 0x00010463, 0x0020a223, 0x0040a183)
  // exercises/五级流水线集成路线.md 中以 jal x0, done 收尾的完整程序。
  private val integrated = Seq(
    0x000010b7, 0x00700113, 0x00510193, 0x0030a023, 0x0000a203,
    0x00320463, 0xfff00293, 0x00220333, 0x0060a223, 0x0000006f
  )

  private case class Retirement(index: Int, rd: Int = 0, data: Int = 0)
  private case class Access(addr: Int, write: Boolean, data: Int)
  private val branchCommits = Seq(Retirement(0, 1, 0x1000), Retirement(1, 2, 19),
    Retirement(2), Retirement(3), Retirement(4, 3, 19))
  private val branchBus = Seq(Access(0x1004, true, 19), Access(0x1004, false, 19))
  private val integratedCommits = Seq(Retirement(0, 1, 0x1000), Retirement(1, 2, 7),
    Retirement(2, 3, 12), Retirement(3), Retirement(4, 4, 12), Retirement(5),
    Retirement(7, 6, 19), Retirement(8), Retirement(9))
  private val integratedBus = Seq(Access(0x1000, true, 12), Access(0x1000, false, 12),
    Access(0x1004, true, 19))

  private def checkProgram(program: Seq[Int], commits: Seq[Retirement], bus: Seq[Access],
                           loopsAtEnd: Boolean, insertWaits: Boolean, initialCommitPause: Int = 0): Unit = {
    simulate(new ProgramTestTop(insertWaits)) { dut =>
      val rom = program.zipWithIndex.map { case (inst, index) =>
        (entry + 4 * index) -> (BigInt(inst) & 0xffffffffL)
      }.toMap
      val random = new scala.util.Random(256)
      var retired = 0
      var requests = 0
      var responses = 0
      var requestWaits = 0
      var responseWaits = 0
      var commitWaits = 0
      var firstCommit = 0
      var finishCycle = 0
      for (cycle <- 1 to 160) {
        val inst = rom.get(dut.fetchAddr.peek().litValue)
        dut.instruction.valid.poke(inst.isDefined.B)
        dut.instruction.bits.poke(inst.getOrElse(BigInt(0)).U)
        dut.allowReq.poke((!insertWaits || random.nextInt(4) == 0).B)
        dut.allowResp.poke((!insertWaits || random.nextInt(4) == 0).B)
        val commitReady = cycle > initialCommitPause && (!insertWaits || random.nextBoolean())
        dut.io.commit.ready.poke(commitReady.B)
        if (!commitReady && dut.io.commit.valid.peek().litToBoolean) commitWaits += 1
        if (dut.reqWaiting.peek().litToBoolean) requestWaits += 1
        if (dut.respWaiting.peek().litToBoolean) responseWaits += 1

        if (dut.request.valid.peek().litToBoolean) {
          assert(requests < bus.size, "额外访存请求")
          val access = bus(requests)
          dut.request.bits.addr.expect(access.addr.U)
          dut.request.bits.write.expect(access.write.B)
          dut.request.bits.wmask.expect((if (access.write) 15 else 0).U)
          if (access.write) dut.request.bits.wdata.expect(access.data.U)
          requests += 1
        }
        if (dut.response.valid.peek().litToBoolean) {
          assert(responses < requests, "未发请求或重复响应")
          val access = bus(responses)
          dut.response.bits.error.expect(false.B)
          if (!access.write) dut.response.bits.rdata.expect(access.data.U)
          responses += 1
        }
        if (commitReady && dut.io.commit.valid.peek().litToBoolean) {
          assert(loopsAtEnd || retired < commits.size, "程序结束后出现额外提交")
          val expected = commits(retired.min(commits.size - 1))
          val bits = dut.io.commit.bits
          val pc = entry + 4 * expected.index
          bits.pc.expect(pc.U)
          bits.inst.expect(rom(pc).U)
          bits.illegal.expect(false.B)
          bits.targetMisaligned.expect(false.B)
          bits.addrMisaligned.expect(false.B)
          bits.accessFault.expect(false.B)
          bits.regWrite.expect((expected.rd != 0).B)
          if (expected.rd != 0) {
            bits.rd.expect(expected.rd.U)
            bits.wdata.expect(expected.data.U)
          }
          retired += 1
          if (retired == 1) firstCommit = cycle
          if (retired == commits.size) finishCycle = cycle
        }
        dut.clock.step()
      }
      assert(finishCycle > 0 && (!loopsAtEnd || retired > commits.size))
      assert(requests == bus.size && responses == bus.size)
      if (insertWaits) assert(requestWaits > 0 && responseWaits > 0)
      if (initialCommitPause > 0) assert(commitWaits > 0)
      val finalWords = bus.collect { case Access(addr, true, data) => addr -> data }.toMap
      for ((addr, data) <- finalWords) {
        dut.ramWords((addr - 0x1000) / 4).expect(data.U)
      }
      def finalValue(rd: Int): Int = commits.reverseIterator.find(_.rd == rd).map(_.data).getOrElse(0)
      dut.x5.expect(finalValue(5).U)
      dut.x6.expect(finalValue(6).U)
      info(s"首条/程序末条提交于第 $firstCommit/$finishCycle 拍，请求/响应各 $requests 次，请求等待 $requestWaits 拍、响应等待 $responseWaits 拍")
    }
  }

  test("三条独立 ADDI 在提交端畅通和暂停后均各提交一次") {
    val program = Seq(0x00700093, 0x00700113, 0x00700193)
    val commits = Seq(Retirement(0, 1, 7), Retirement(1, 2, 7), Retirement(2, 3, 7))
    for (pause <- Seq(0, 12)) {
      checkProgram(program, commits, Seq.empty, loopsAtEnd = false, insertWaits = false, initialCommitPause = pause)
    }
  }

  test("未跳转 BEQ 顺序执行 SW 和 LW，实际 RAM 返回 19") {
    checkProgram(notTaken, branchCommits, branchBus, loopsAtEnd = false, insertWaits = false)
  }

  test("综合程序的退休轨迹、x5/x6 和 RAM 签名正确") {
    checkProgram(integrated, integratedCommits, integratedBus, loopsAtEnd = true, insertWaits = false)
  }

  test("同一综合程序经过可复现的访存等待和提交背压，结果一致") {
    checkProgram(integrated, integratedCommits, integratedBus, loopsAtEnd = true, insertWaits = true)
  }

  test("SUB 等待较新的 LW 写 x9，使用 AUIPC 的 PC 相对结果作为第二个源") {
    val program = Seq(
      0x000010b7, // lui   x1, 0x1
      0x80000397, // auipc x7, 0x80000：0x80000004 + 0x80000000 回绕为 4
      0x01300113, // addi  x2, x0, 19
      0x0020a023, // sw    x2, 0(x1)
      0x06f00493, // addi  x9, x0, 111
      0x0000a483, // lw    x9, 0(x1)
      0x40748333  // sub   x6, x9, x7：19 - 4 = 15
    )
    val commits = Seq(Retirement(0, 1, 0x1000), Retirement(1, 7, 4), Retirement(2, 2, 19),
      Retirement(3), Retirement(4, 9, 111), Retirement(5, 9, 19), Retirement(6, 6, 15))
    val bus = Seq(Access(0x1000, true, 19), Access(0x1000, false, 19))
    checkProgram(program, commits, bus, loopsAtEnd = false, insertWaits = true)
  }
}
