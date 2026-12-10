//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest.ChiselSim
import chisel3.util.Valid
import org.scalatest.funsuite.AnyFunSuite

// 只观察现有 EX 握手和重定向，在测试中区分“跳转正在等 MEM”与“跳转已经发出”。
class RedirectProbeCPU extends CPU {
  val stalledJump = IO(Valid(UInt(32.W)))
  val redirect = IO(Valid(UInt(32.W)))
  val op = exu.io.in.bits.op
  stalledJump.valid := exu.io.out.valid && !exu.io.out.ready &&
    (op === DecodeOp.JAL || op === DecodeOp.JALR)
  stalledJump.bits := exu.io.in.bits.pc
  redirect.valid := exu.io.redirectValid
  redirect.bits := exu.io.redirectPC
}

class CPUControlFlowSpec extends AnyFunSuite with ChiselSim {
  private implicit val gateSimulator: HasSimulator = HasSimulator.simulators.verilator(
    svsim.CommonCompilationSettings(),
    svsim.verilator.Backend.CompilationSettings.default.withDisabledWarnings(Seq("UNOPTFLAT"))
  )

  private def checkTakenBranch(wrongPathInst: Int): Unit = {
    simulate(new CPU) { cpu =>
      val entry = BigInt("80000000", 16)
      val program = Map(
        entry       -> 0x00000463,  // beq x0, x0, target
        (entry + 4) -> wrongPathInst,
        (entry + 8) -> 0x00700113   // target: addi x2, x0, 7
      )
      val expectedPCs = Seq(entry, entry + 8)
      val commit = cpu.io.commit
      commit.ready.poke(true.B)
      cpu.io.dmemReq.ready.poke(true.B)
      cpu.io.dmemResp.valid.poke(false.B)
      cpu.io.dmemResp.bits.rdata.poke(0.U)
      cpu.io.dmemResp.bits.error.poke(false.B)

      var retired = 0
      for (_ <- 0 until 40) {
        val instruction = program.get(cpu.io.imemAddr.peek().litValue)
        cpu.io.imemValid.poke(instruction.isDefined.B)
        cpu.io.imemInst.poke(instruction.getOrElse(0).U)
        // ready 始终为真，这里若出现 valid，当前沿就会有一次实际访存。
        cpu.io.dmemReq.valid.expect(false.B)
        if (commit.valid.peek().litToBoolean) {
          assert(retired < expectedPCs.size, "出现额外提交")
          val pc = expectedPCs(retired)
          commit.bits.pc.expect(pc.U)
          commit.bits.inst.expect(program(pc).U)
          commit.bits.illegal.expect(false.B)
          commit.bits.targetMisaligned.expect(false.B)
          commit.bits.addrMisaligned.expect(false.B)
          commit.bits.accessFault.expect(false.B)
          commit.bits.regWrite.expect((pc == entry + 8).B)
          if (pc == entry + 8) {
            commit.bits.rd.expect(2.U)
            commit.bits.wdata.expect(7.U)
          }
          retired += 1
        }
        cpu.clock.step()
      }
      assert(retired == expectedPCs.size)
    }
  }

  test("BEQ 跳过写 x1 的错路径指令，目标指令写 x2 一次") {
    checkTakenBranch(0x06300093) // addi x1, x0, 99
  }

  test("BEQ 冲刷错路径 SW，全程无数据 RAM 请求") {
    checkTakenBranch(0x00102023) // sw x1, 0(x0)
  }

  test("JAL 等待较老 LW 后只重定向一次，JALR 清除奇数目标最低位并保存返回地址") {
    simulate(new RedirectProbeCPU) { cpu =>
      val entry = BigInt("80000000", 16)
      val words = Vector(
        0x000010b7,  // +0  lui  x1, 1
        0x0000a003,  // +4  lw   x0, 0(x1)    仍须访问 RAM
        0x010002ef,  // +8  jal  x5, +16       目标 +24，链接值 +12
        0x00128413,  // +12 addi x8, x5, 1     从子程序返回后才执行
        0x0180006f,  // +16 jal  x0, +24       目标 +40
        0x0080a223,  // +20 sw   x8, 4(x1)     错路径
        0x00128313,  // +24 addi x6, x5, 1     奇数地址 entry+13
        0x000303e7,  // +28 jalr x7, 0(x6)     目标 +12，链接值 +32
        0x06300493,  // +32 addi x9, x0, 99    错路径
        0x0090a223,  // +36 sw   x9, 4(x1)     错路径
        0x00038533   // +40 add  x10, x7, x0
      )
      val rom = words.indices.map(i => (entry + 4*i) -> words(i)).toMap
      val expectedOffsets = Seq(0, 4, 8, 24, 28, 12, 16, 40)
      val writes = Map(
        0 -> (1, BigInt(0x1000)), 8 -> (5, entry + 12), 24 -> (6, entry + 13),
        28 -> (7, entry + 32), 12 -> (8, entry + 13), 40 -> (10, entry + 32)
      )
      val redirects = scala.collection.mutable.ArrayBuffer.empty[BigInt]
      var firstJumpStalls = 0
      var responseAt = Option.empty[Int]
      var retired = 0
      cpu.io.commit.ready.poke(true.B)
      cpu.io.dmemReq.ready.poke(true.B)
      cpu.io.dmemResp.bits.error.poke(false.B)
      cpu.io.dmemResp.bits.rdata.poke(0.U)
      for (cycle <- 0 until 80) {
        val word = rom.get(cpu.io.imemAddr.peek().litValue)
        cpu.io.imemValid.poke(word.isDefined.B)
        cpu.io.imemInst.poke(word.getOrElse(0).U)
        val responding = responseAt.contains(cycle)
        cpu.io.dmemResp.valid.poke(responding.B)
        if (cpu.io.dmemReq.valid.peek().litToBoolean) {
          assert(responseAt.isEmpty, "出现额外访存")
          cpu.io.dmemReq.bits.write.expect(false.B)
          cpu.io.dmemReq.bits.addr.expect(0x1000.U)
          responseAt = Some(cycle + 5)
        }
        if (responding) cpu.io.dmemResp.ready.expect(true.B)
        if (cpu.stalledJump.valid.peek().litToBoolean) {
          cpu.redirect.valid.expect(false.B)
          if (cpu.stalledJump.bits.peek().litValue == entry + 8) firstJumpStalls += 1
        }
        if (cpu.redirect.valid.peek().litToBoolean) redirects += cpu.redirect.bits.peek().litValue
        if (cpu.io.commit.valid.peek().litToBoolean) {
          assert(retired < expectedOffsets.size, "出现额外提交")
          val offset = expectedOffsets(retired)
          val packet = cpu.io.commit.bits
          packet.pc.expect((entry + offset).U)
          packet.inst.expect(words(offset / 4).U)
          packet.illegal.expect(false.B)
          packet.targetMisaligned.expect(false.B)
          packet.addrMisaligned.expect(false.B)
          packet.accessFault.expect(false.B)
          packet.regWrite.expect(writes.contains(offset).B)
          writes.get(offset).foreach { case (rd, data) =>
            packet.rd.expect(rd.U)
            packet.wdata.expect(data.U)
          }
          retired += 1
        }
        cpu.clock.step()
      }
      assert(responseAt.isDefined && firstJumpStalls >= 2)
      assert(redirects.toList == List(entry + 24, entry + 12, entry + 40))
      assert(retired == expectedOffsets.size)
    }
  }
}
