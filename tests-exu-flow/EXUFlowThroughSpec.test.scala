//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 独立检查直通版的公开行为：空时直通，阻塞时保存，满时先交付旧包。
class EXUFlowThroughSpec extends AnyFunSuite with ChiselSim {
  private val mask = (BigInt(1) << 32) - 1
  private def word(n: BigInt): BigInt = n & mask

  private def drive(d: EXUFlowThrough, op: Int = 1, a: BigInt = 2, b: BigInt = 3,
                    pc: BigInt = 0x1000, imm: BigInt = 16, rd: Int = 5): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.in.bits.pc.poke(word(pc).U)
    d.io.in.bits.inst.poke("h12345678".U)
    d.io.in.bits.rs1.poke(1.U)
    d.io.in.bits.rs2.poke(2.U)
    d.io.in.bits.rd.poke(rd.U)
    d.io.in.bits.src1.poke(word(a).U)
    d.io.in.bits.src2.poke(word(b).U)
    d.io.in.bits.imm.poke(word(imm).U)
    d.io.in.bits.op.poke(op.U)
    d.io.in.bits.usesRs1.poke(Set(1, 2, 3, 4, 5, 6, 10).contains(op).B)
    d.io.in.bits.usesRs2.poke(Set(1, 2, 5, 6).contains(op).B)
    d.io.in.bits.regWrite.poke((Set(1, 2, 3, 4, 7, 8, 9, 10).contains(op) && rd != 0).B)
    d.io.in.bits.memRead.poke((op == 4).B)
    d.io.in.bits.memWrite.poke((op == 5).B)
    d.io.in.bits.illegal.poke(false.B)
  }

  private def start(d: EXUFlowThrough, ready: Boolean = true): Unit = {
    d.io.flush.poke(false.B)
    d.io.out.ready.poke(ready.B)
    drive(d)
  }

  private def noRedirect(d: EXUFlowThrough): Unit = {
    d.io.redirectValid.expect(false.B)
    d.io.redirectPC.expect(0.U)
  }

  private def noEffects(d: EXUFlowThrough): Unit = {
    d.io.out.bits.result.expect(0.U)
    d.io.out.bits.memAddr.expect(0.U)
    d.io.out.bits.storeData.expect(0.U)
    d.io.out.bits.regWrite.expect(false.B)
    d.io.out.bits.memRead.expect(false.B)
    d.io.out.bits.memWrite.expect(false.B)
    noRedirect(d)
  }

  test("空缓存且下游就绪时同拍直通，交付后不在下一拍重复输出") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.pc.expect(0x1000.U)
      d.io.out.bits.inst.expect("h12345678".U)
      d.io.out.bits.rd.expect(5.U)
      d.io.out.bits.result.expect(5.U)
      noRedirect(d)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      for (_ <- 0 until 3) {
        d.io.out.valid.expect(false.B)
        d.io.in.ready.expect(true.B)
        noRedirect(d)
        d.clock.step()
      }
    }
  }

  test("暂停时接收并保存完整 SW 包，上游无新指令也能独立交付旧包") {
    simulate(new EXUFlowThrough) { d =>
      start(d, ready = false)
      drive(d, op = 5, a = 0x2000, b = BigInt("deadbeef", 16), imm = -4, rd = 7)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(true.B)
      d.clock.step() // 输入已接收，输出尚未被接收，必须保存 SW。
      drive(d, op = 9, pc = 0x3000) // 改变后续输入不能污染已保存的 SW。
      d.io.in.valid.poke(false.B)
      for (_ <- 0 until 3) {
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.pc.expect(0x1000.U)
        d.io.out.bits.inst.expect("h12345678".U)
        d.io.out.bits.rd.expect(7.U)
        d.io.out.bits.result.expect(0.U)
        d.io.out.bits.memAddr.expect(0x1ffc.U)
        d.io.out.bits.storeData.expect("hdeadbeef".U)
        d.io.out.bits.regWrite.expect(false.B)
        d.io.out.bits.memRead.expect(false.B)
        d.io.out.bits.memWrite.expect(true.B)
        d.io.out.bits.illegal.expect(false.B)
        d.io.out.bits.targetMisaligned.expect(false.B)
        noRedirect(d)
        d.clock.step()
      }
      d.io.out.ready.poke(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.memAddr.expect(0x1ffc.U)
      d.clock.step()
      d.io.out.valid.expect(false.B)
      noRedirect(d)
    }
  }

  test("满缓存优先输出旧普通包，同时接收下一包替换，顺序不颠倒") {
    simulate(new EXUFlowThrough) { d =>
      start(d, ready = false)
      d.clock.step() // 保存 A：PC=0x1000，结果=5。
      d.io.out.ready.poke(true.B)
      for (n <- 1 to 5) {
        drive(d, a = n + 2, b = 3, pc = 0x1000 + 4 * n)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        d.io.out.bits.pc.expect((0x1000 + 4 * (n - 1)).U)
        d.io.out.bits.result.expect((n + 4).U)
        noRedirect(d)
        d.clock.step()
      }
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.pc.expect(0x1014.U)
      d.io.out.bits.result.expect(10.U)
      d.clock.step()
      d.io.out.valid.expect(false.B)
    }
  }

  test("空缓存的跳转可当拍输入交付并重定向，连续跳转不被自身重定向阻塞") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      drive(d, op = 9, pc = 0x1000, imm = 16)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.result.expect(0x1004.U)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x1010.U)
      d.clock.step()
      drive(d, op = 10, a = 0x3001, pc = 0x1010, imm = 4)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.result.expect(0x1014.U)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x3004.U)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      noRedirect(d)
    }
  }

  test("替换进入缓存的跳转不提前重定向，旧跳转交付时拒收年轻指令") {
    simulate(new EXUFlowThrough) { d =>
      start(d, ready = false)
      d.clock.step() // 缓存旧 ADD。
      d.io.out.ready.poke(true.B)
      drive(d, op = 9, pc = 0x1004, imm = 16)
      d.io.out.bits.pc.expect(0x1000.U)
      d.io.out.bits.result.expect(5.U)
      d.io.in.ready.expect(true.B)
      noRedirect(d) // 本拍交付的是 ADD，JAL 只进入缓存。
      d.clock.step()
      d.io.out.ready.poke(false.B)
      drive(d, pc = 0x1008, a = 90, b = 9) // 顺序路径上的年轻指令。
      for (_ <- 0 until 2) {
        d.io.out.valid.expect(true.B)
        d.io.out.bits.pc.expect(0x1004.U)
        d.io.out.bits.result.expect(0x1008.U)
        d.io.in.ready.expect(false.B)
        noRedirect(d)
        d.clock.step()
      }
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.regWrite.expect(true.B)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x1014.U)
      d.clock.step()
      drive(d, pc = 0x1014, a = 8, b = 9) // 顶层已清除错误路径，提供目标路径。
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.pc.expect(0x1014.U)
      d.io.out.bits.result.expect(17.U)
      noRedirect(d)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
    }
  }

  test("flush 同拍屏蔽空缓存直通与已缓存跳转，解除后旧包不复活") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      drive(d, op = 9)
      d.io.flush.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      noRedirect(d)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.out.ready.poke(false.B)
      drive(d, op = 9)
      d.clock.step() // 保存跳转后再进行 flush。
      d.io.out.ready.poke(true.B)
      d.io.flush.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      noRedirect(d)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      noRedirect(d)
    }
  }

  test("复位屏蔽传输并丢弃已缓存跳转，解除后新输入可以重新直通") {
    simulate(new EXUFlowThrough) { d =>
      start(d, ready = false)
      drive(d, op = 9)
      d.clock.step()
      d.io.out.ready.poke(true.B)
      d.reset.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      noRedirect(d)
      d.clock.step(2)
      d.reset.poke(false.B)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      noRedirect(d)
      drive(d, a = 12, b = 13, pc = 0x4000)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.pc.expect(0x4000.U)
      d.io.out.bits.result.expect(25.U)
    }
  }

  test("非法和目标未对齐故障可直通或缓存交付，不重定向且不误阻止普通替换") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      for ((op, markedIllegal, misaligned) <- Seq((15, false, false), (9, true, false), (9, false, true))) {
        drive(d, op = op, imm = 2)
        d.io.in.bits.illegal.poke(markedIllegal.B)
        d.io.in.bits.regWrite.poke(true.B)
        d.io.in.bits.memRead.poke(true.B)
        d.io.in.bits.memWrite.poke(true.B)
        d.io.out.ready.poke(true.B)
        d.io.in.ready.expect(true.B)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.illegal.expect((op == 15 || markedIllegal).B)
        d.io.out.bits.targetMisaligned.expect(misaligned.B)
        noEffects(d)
        d.io.out.ready.poke(false.B)
        d.clock.step() // 输入交付、输出未交付，保存故障包。
        drive(d, a = 7, b = 8, pc = 0x2000)
        d.io.in.ready.expect(false.B)
        d.io.out.bits.illegal.expect((op == 15 || markedIllegal).B)
        d.io.out.bits.targetMisaligned.expect(misaligned.B)
        d.io.out.bits.pc.expect(0x1000.U)
        d.io.out.bits.inst.expect("h12345678".U)
        d.io.out.bits.rd.expect(5.U)
        noEffects(d)
        d.io.out.ready.poke(true.B)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B) // 故障 JAL 没有普通跳转事件，可以接受替换。
        noEffects(d)
        d.clock.step()
        d.io.in.valid.poke(false.B)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.pc.expect(0x2000.U)
        d.io.out.bits.result.expect(15.U)
        d.io.out.bits.illegal.expect(false.B)
        d.io.out.bits.targetMisaligned.expect(false.B)
        d.clock.step()
        d.io.out.valid.expect(false.B)
      }
    }
  }

  test("空缓存无有效输入时不能占用空位，反复暂停恢复也不产生幽灵包") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      drive(d, op = 9)
      d.io.in.valid.poke(false.B)
      for (n <- 0 until 8) {
        d.io.out.ready.poke((n % 3 == 0).B)
        d.io.in.ready.expect(true.B)
        d.io.out.valid.expect(false.B)
        noRedirect(d)
        d.clock.step()
      }
      d.io.out.ready.poke(false.B)
      drive(d, a = 4, b = 6)
      d.io.in.ready.expect(true.B)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.ready.poke(true.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.result.expect(10.U)
      noRedirect(d)
      d.clock.step()
      d.io.out.valid.expect(false.B)
    }
  }

  test("固定种子输入空拍与背压交错时，记分板确认 48 条结果无丢失无重复且顺序正确") {
    simulate(new EXUFlowThrough) { d =>
      start(d)
      val random = new scala.util.Random(20261014L)
      val pending = scala.collection.mutable.Queue.empty[(Int, Int)]
      var sent = 0
      var received = 0
      var presenting = false
      for (cycle <- 0 until 240) {
        if (!presenting && sent < 48 && (cycle >= 160 || random.nextInt(4) != 0)) presenting = true
        val result = sent * 7 + 5
        val pc = 0x4000 + 4 * sent
        drive(d, a = sent * 7, b = 5, pc = pc)
        d.io.in.valid.poke(presenting.B)
        val ready = cycle >= 160 || random.nextInt(3) != 0
        d.io.out.ready.poke(ready.B)
        val expected = pending.headOption.orElse(if (presenting) Some((pc, result)) else None)
        d.io.out.valid.expect(expected.isDefined.B)
        d.io.in.ready.expect((pending.isEmpty || ready).B)
        expected.foreach { case (expectedPC, expectedResult) =>
          d.io.out.bits.pc.expect(expectedPC.U)
          d.io.out.bits.result.expect(expectedResult.U)
        }
        noRedirect(d)
        val inputFire = presenting && d.io.in.ready.peek().litToBoolean
        val outputFire = ready && d.io.out.valid.peek().litToBoolean
        if (inputFire) {
          pending.enqueue((pc, result))
          sent += 1
          presenting = false
        }
        if (outputFire) {
          assert(pending.nonEmpty, s"cycle=$cycle：输出了未接收的指令")
          val (expectedPC, expectedResult) = pending.dequeue()
          d.io.out.bits.pc.expect(expectedPC.U)
          d.io.out.bits.result.expect(expectedResult.U)
          received += 1
        }
        assert(pending.size <= 1, s"cycle=$cycle：单项缓存接受了过多未交付指令")
        d.clock.step()
      }
      assert(sent == 48 && received == 48 && pending.isEmpty,
        s"接收 $sent 条，交付 $received 条，剩余 ${pending.size} 条")
      d.io.out.valid.expect(false.B)
    }
  }
}
