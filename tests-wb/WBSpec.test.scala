//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// scala-cli test WB.scala tests-wb --server=false --test-framework org.scalatest.tools.Framework
// 只检查公开端口。提交候选包与真正发生的寄存器写入/退休/异常事件分开验证。
class WBSpec extends AnyFunSuite with ChiselSim {
  private val mask = (BigInt(1) << 32) - 1
  private def word(value: BigInt): BigInt = value & mask

  private case class Packet(
    pc: BigInt = BigInt("80000100", 16),
    inst: BigInt = BigInt("ffffffff", 16),
    rd: Int = 5,
    result: BigInt = BigInt("89abcdef", 16),
    regWrite: Boolean = true,
    illegal: Boolean = false,
    targetMisaligned: Boolean = false,
    addrMisaligned: Boolean = false,
    accessFault: Boolean = false
  ) {
    def fault: Boolean = illegal || targetMisaligned || addrMisaligned || accessFault
    def writes: Boolean = regWrite && rd != 0 && !fault
  }

  private def drive(d: WB, p: Packet, valid: Boolean = true): Unit = {
    d.io.in.valid.poke(valid.B)
    d.io.in.bits.pc.poke(word(p.pc).U)
    d.io.in.bits.inst.poke(word(p.inst).U)
    d.io.in.bits.rd.poke(p.rd.U)
    d.io.in.bits.result.poke(word(p.result).U)
    d.io.in.bits.regWrite.poke(p.regWrite.B)
    d.io.in.bits.illegal.poke(p.illegal.B)
    d.io.in.bits.targetMisaligned.poke(p.targetMisaligned.B)
    d.io.in.bits.addrMisaligned.poke(p.addrMisaligned.B)
    d.io.in.bits.accessFault.poke(p.accessFault.B)
  }

  private def defaults(d: WB): Unit = {
    d.reset.poke(false.B)
    d.io.flush.poke(false.B)
    d.io.out.ready.poke(false.B)
    drive(d, Packet(), valid = false)
  }

  private def candidate(d: WB, p: Packet): Unit = {
    d.io.out.bits.pc.expect(word(p.pc).U)
    d.io.out.bits.inst.expect(word(p.inst).U)
    d.io.out.bits.rd.expect(p.rd.U)
    d.io.out.bits.wdata.expect((if (p.writes) word(p.result) else BigInt(0)).U)
    d.io.out.bits.regWrite.expect(p.writes.B)
    d.io.out.bits.illegal.expect(p.illegal.B)
    d.io.out.bits.targetMisaligned.expect(p.targetMisaligned.B)
    d.io.out.bits.addrMisaligned.expect(p.addrMisaligned.B)
    d.io.out.bits.accessFault.expect(p.accessFault.B)
  }

  private def events(d: WB, p: Packet, write: Boolean = false,
                     retire: Boolean = false, trap: Boolean = false): Unit = {
    val addr = if (write) p.rd else 0
    val data = if (write) word(p.result) else BigInt(0)
    d.io.rfWen.expect(write.B)
    d.io.rfWaddr.expect(addr.U)
    d.io.rfWdata.expect(data.U)
    d.io.wbValid.expect(write.B)
    d.io.wbRd.expect(addr.U)
    d.io.wbData.expect(data.U)
    d.io.retireValid.expect(retire.B)
    d.io.trapValid.expect(trap.B)
  }

  test("气泡没有写口旁路退休或异常事件，ready 不依赖输入 valid") {
    simulate(new WB) { d =>
      defaults(d)
      for (ready <- Seq(false, true); fault <- Seq(false, true)) {
        val p = Packet(accessFault = fault)
        drive(d, p, valid = false)
        d.io.out.ready.poke(ready.B)
        d.io.out.valid.expect(false.B)
        d.io.in.ready.expect(ready.B)
        candidate(d, p) // 数据位可有候选内容，但不是一次交付。
        events(d, p)
        d.clock.step()
        events(d, p)
      }
    }
  }

  test("普通结果同拍交付并写回，保留完整位宽和元数据且不重新解析 inst") {
    simulate(new WB) { d =>
      defaults(d)
      d.io.out.ready.poke(true.B)
      val cases = Seq(
        Packet(pc = 0, inst = 0, rd = 1, result = 0),
        Packet(pc = BigInt("fffffffc", 16), rd = 31, result = BigInt("ffffffff", 16)),
        Packet(pc = BigInt("80000000", 16), inst = 0x23, rd = 16, result = BigInt("80000000", 16))
      )
      for (p <- cases) {
        drive(d, p)
        // 第一次时钟沿之前就应可交付，WB 不能多加一拍缓存。
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        candidate(d, p)
        events(d, p, write = true, retire = true)
        d.clock.step()
      }
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      events(d, cases.last)
    }
  }

  test("不写寄存器的普通指令仍退休，写口和旁路地址数据归零") {
    simulate(new WB) { d =>
      defaults(d)
      d.io.out.ready.poke(true.B)
      for (inst <- Seq(BigInt("0020a023", 16), BigInt("00208063", 16))) {
        val p = Packet(inst = inst, rd = 17, regWrite = false)
        drive(d, p)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        candidate(d, p)
        events(d, p, retire = true)
        d.clock.step()
      }
    }
  }

  test("写 x0 的无故障指令仍退休，但不能写寄存器或提供有效旁路") {
    simulate(new WB) { d =>
      defaults(d)
      d.io.out.ready.poke(true.B)
      val p = Packet(rd = 0, result = BigInt("ffffffff", 16), regWrite = true)
      drive(d, p)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
      candidate(d, p)
      events(d, p, retire = true)
      d.clock.step()
    }
  }

  test("四类故障及其组合均原样交付，只触发 trap 而不退休或写回") {
    simulate(new WB) { d =>
      defaults(d)
      d.io.out.ready.poke(true.B)
      for (flags <- 1 until 16) {
        withClue(s"故障组合 $flags: ") {
          val p = Packet(
            pc = BigInt("80000200", 16) + 4 * flags, rd = flags + 1,
            illegal = (flags & 1) != 0,
            targetMisaligned = (flags & 2) != 0,
            addrMisaligned = (flags & 4) != 0,
            accessFault = (flags & 8) != 0
          )
          drive(d, p)
          d.io.out.valid.expect(true.B) // 异常包不能通过抹掉 valid 丢弃。
          d.io.in.ready.expect(true.B)
          candidate(d, p)
          events(d, p, trap = true)
          d.clock.step()
        }
      }
    }
  }

  test("下游暂停时保留有效候选包但没有副作用，恢复 ready 当拍才写回") {
    simulate(new WB) { d =>
      defaults(d)
      val p = Packet(rd = 23, result = 456)
      drive(d, p)
      for (_ <- 0 until 4) {
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(false.B)
        candidate(d, p)
        events(d, p)
        d.clock.step()
      }
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(true.B)
      candidate(d, p)
      events(d, p, write = true, retire = true)
      d.clock.step()
      d.io.in.valid.poke(false.B) // 上游在真正交付后撤销本条。
      d.io.out.valid.expect(false.B)
      events(d, p)
      d.clock.step(2)
      events(d, p)
    }
  }

  test("故障候选包在暂停期间不提前触发 trap，交付后不残留到下一条") {
    simulate(new WB) { d =>
      defaults(d)
      val bad = Packet(targetMisaligned = true, accessFault = true)
      drive(d, bad)
      for (_ <- 0 until 3) {
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(false.B)
        candidate(d, bad)
        events(d, bad)
        d.clock.step()
      }
      d.io.out.ready.poke(true.B)
      events(d, bad, trap = true)
      d.clock.step()
      val next = Packet(pc = 0x3000, rd = 9, result = 17)
      drive(d, next)
      candidate(d, next)
      events(d, next, write = true, retire = true)
      d.clock.step()
    }
  }

  test("连续相同数据每拍都算独立交付，连续不同指令也不需要空拍") {
    simulate(new WB) { d =>
      defaults(d)
      d.io.out.ready.poke(true.B)
      val repeated = Packet(rd = 7, result = 42)
      drive(d, repeated)
      for (_ <- 0 until 4) {
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        candidate(d, repeated)
        events(d, repeated, write = true, retire = true)
        d.clock.step() // 连续 valid 表示每拍都有一条，不能只在上升沿产生一次事件。
      }
      val following = Seq(
        repeated.copy(pc = 0x2000, rd = 8, result = 11),
        repeated.copy(pc = 0x2004, regWrite = false),
        repeated.copy(pc = 0x2008, illegal = true),
        repeated.copy(pc = 0x200c, rd = 31, result = 0)
      )
      for (p <- following) {
        drive(d, p)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        candidate(d, p)
        events(d, p, write = p.writes, retire = !p.fault, trap = p.fault)
        d.clock.step()
      }
    }
  }

  test("flush 当拍即使双方愿意交付也禁止所有事件，上游撤销后旧包不复活") {
    simulate(new WB) { d =>
      defaults(d)
      for (p <- Seq(Packet(), Packet(accessFault = true)); ready <- Seq(false, true)) {
        drive(d, p)
        d.io.out.ready.poke(ready.B)
        d.io.flush.poke(true.B)
        for (_ <- 0 until 2) {
          d.io.in.ready.expect(false.B)
          d.io.out.valid.expect(false.B)
          events(d, p)
          d.clock.step()
        }
        // WB 无内部缓存；被冲刷的输入必须由上游撤销。
        d.io.in.valid.poke(false.B)
        d.io.flush.poke(false.B)
        d.io.in.ready.expect(ready.B)
        d.io.out.valid.expect(false.B)
        events(d, p)
        d.clock.step()
      }
      val next = Packet(pc = 0x4000, rd = 2, result = 99)
      drive(d, next)
      d.io.out.ready.poke(true.B)
      candidate(d, next)
      events(d, next, write = true, retire = true)
      d.clock.step()
    }
  }

  test("复位当拍屏蔽握手写口旁路退休和异常，解除后组合恢复") {
    simulate(new WB) { d =>
      defaults(d)
      for (p <- Seq(Packet(), Packet(illegal = true)); ready <- Seq(false, true)) {
        drive(d, p)
        d.io.out.ready.poke(ready.B)
        d.reset.poke(true.B)
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        events(d, p)
        d.clock.step()
        d.io.in.valid.poke(false.B)
        d.reset.poke(false.B)
        d.io.in.ready.expect(ready.B)
        d.io.out.valid.expect(false.B)
        events(d, p)
        d.clock.step()
      }
      val next = Packet(pc = 0x5000, rd = 4, result = BigInt("fedcba98", 16))
      drive(d, next)
      d.io.out.ready.poke(true.B)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
      candidate(d, next)
      events(d, next, write = true, retire = true)
    }
  }

  test("固定种子混合气泡背压冲刷及结果，写回序列与退休异常计数一致") {
    simulate(new WB) { d =>
      defaults(d)
      val random = new scala.util.Random(20261020L)
      val actualRegisters = Array.fill[BigInt](32)(0)
      val expectedRegisters = Array.fill[BigInt](32)(0)
      var pending: Option[Packet] = None
      var accepted = 0
      var retired = 0
      var trapped = 0
      var actualWrites = Vector.empty[(Int, BigInt)]
      var expectedWrites = Vector.empty[(Int, BigInt)]

      def randomPacket(): Packet = {
        val flags = if (random.nextInt(3) == 0) 1 + random.nextInt(15) else 0
        Packet(
          pc = BigInt(32, random), inst = BigInt(32, random),
          rd = random.nextInt(32), result = BigInt(32, random),
          regWrite = random.nextBoolean(),
          illegal = (flags & 1) != 0, targetMisaligned = (flags & 2) != 0,
          addrMisaligned = (flags & 4) != 0, accessFault = (flags & 8) != 0
        )
      }

      for (cycle <- 0 until 240) {
        withClue(s"随机周期 $cycle: ") {
          if (pending.isEmpty && random.nextInt(4) != 0) pending = Some(randomPacket())
          val p = pending.getOrElse(randomPacket()) // 气泡时 bits 也可以变化。
          val valid = pending.nonEmpty
          val ready = random.nextBoolean()
          val flush = random.nextInt(13) == 0
          val transfer = valid && ready && !flush
          drive(d, p, valid)
          d.io.out.ready.poke(ready.B)
          d.io.flush.poke(flush.B)
          d.io.out.valid.expect((valid && !flush).B)
          d.io.in.ready.expect((ready && !flush).B)
          candidate(d, p)
          events(d, p, write = transfer && p.writes,
            retire = transfer && !p.fault, trap = transfer && p.fault)

          // 用真实写口驱动一个软件寄存器堆，再与已接受指令的语义结果比较。
          if (d.io.rfWen.peek().litToBoolean) {
            val rd = d.io.rfWaddr.peek().litValue.toInt
            val value = d.io.rfWdata.peek().litValue
            actualRegisters(rd) = value
            actualWrites :+= ((rd, value))
          }
          if (d.io.retireValid.peek().litToBoolean) retired += 1
          if (d.io.trapValid.peek().litToBoolean) trapped += 1
          if (transfer) {
            accepted += 1
            if (p.writes) {
              expectedRegisters(p.rd) = word(p.result)
              expectedWrites :+= ((p.rd, word(p.result)))
            }
          }
          d.clock.step()
          // 背压时继续保留原包；只在交付或被 flush 取消后换下一条。
          if (transfer || flush) pending = None
        }
      }
      assert(actualWrites == expectedWrites, "写回顺序不能遗漏、重复或错误归属")
      assert(actualRegisters.toSeq == expectedRegisters.toSeq, "最终寄存器值应匹配已接受指令")
      assert(actualRegisters(0) == 0, "x0 不能被写回")
      assert(retired + trapped == accepted, "每条交付指令恰好产生退休或异常事件之一")
      assert(retired > 0 && trapped > 0 && actualWrites.nonEmpty, "固定场景应实际覆盖三类事件")
      // 若最后还有被背压的包，先通过明确的取消事件撤销，不能无故丢弃它。
      d.io.flush.poke(true.B)
      d.io.in.valid.poke(false.B)
      d.io.out.ready.poke(true.B)
      d.io.out.valid.expect(false.B)
      events(d, Packet())
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.out.valid.expect(false.B)
      events(d, Packet())
    }
  }
}
