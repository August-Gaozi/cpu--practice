//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 只观察公开接口；重点检查请求与响应同拍握手，以及与延迟响应协议的兼容。
class MEMFastSpec extends AnyFunSuite with ChiselSim {
  private val mask = (BigInt(1) << 32) - 1
  private def word(value: BigInt): BigInt = value & mask

  private def defaults(d: MEMFast): Unit = {
    d.io.flush.poke(false.B)
    d.io.in.valid.poke(false.B)
    d.io.out.ready.poke(true.B)
    d.io.req.ready.poke(false.B)
    d.io.resp.valid.poke(false.B)
    d.io.resp.bits.rdata.poke(0.U)
    d.io.resp.bits.error.poke(false.B)
  }

  private def drive(d: MEMFast, write: Boolean = false, addr: BigInt = 0x2000,
                    data: BigInt = BigInt("deadbeef", 16), pc: BigInt = 0x1000,
                    rd: Int = 5, regWrite: Boolean = true): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.in.bits.pc.poke(word(pc).U)
    d.io.in.bits.inst.poke("h12345678".U)
    d.io.in.bits.rd.poke(rd.U)
    d.io.in.bits.result.poke("hbad0bad0".U) // LW 必须用响应，不能误用候选结果。
    d.io.in.bits.memAddr.poke(word(addr).U)
    d.io.in.bits.storeData.poke(word(data).U)
    d.io.in.bits.regWrite.poke(regWrite.B)
    d.io.in.bits.memRead.poke((!write).B)
    d.io.in.bits.memWrite.poke(write.B)
    d.io.in.bits.illegal.poke(false.B)
    d.io.in.bits.targetMisaligned.poke(false.B)
  }

  private def accept(d: MEMFast): Unit = {
    d.io.in.ready.expect(true.B)
    d.io.req.valid.expect(false.B) // 不允许在输入交付之前直通发出请求。
    d.io.out.valid.expect(false.B)
    d.clock.step()
    d.io.in.valid.poke(false.B)
  }

  private def request(d: MEMFast, write: Boolean = false, addr: BigInt = 0x2000,
                      data: BigInt = BigInt("deadbeef", 16)): Unit = {
    d.io.req.valid.expect(true.B)
    d.io.req.bits.addr.expect(word(addr).U)
    d.io.req.bits.write.expect(write.B)
    d.io.req.bits.wdata.expect((if (write) word(data) else BigInt(0)).U)
    d.io.req.bits.wmask.expect((if (write) 15 else 0).U)
    d.io.in.ready.expect(false.B)
  }

  private def response(d: MEMFast, data: BigInt, error: Boolean = false): Unit = {
    d.io.resp.valid.poke(true.B)
    d.io.resp.bits.rdata.poke(word(data).U)
    d.io.resp.bits.error.poke(error.B)
    d.io.resp.ready.expect(true.B)
  }

  private def completed(d: MEMFast, result: BigInt, regWrite: Boolean,
                        pc: BigInt = 0x1000, rd: Int = 5,
                        error: Boolean = false): Unit = {
    d.io.out.valid.expect(true.B)
    d.io.out.bits.pc.expect(word(pc).U)
    d.io.out.bits.inst.expect("h12345678".U)
    d.io.out.bits.rd.expect(rd.U)
    d.io.out.bits.result.expect(word(result).U)
    d.io.out.bits.regWrite.expect(regWrite.B)
    d.io.out.bits.illegal.expect(false.B)
    d.io.out.bits.targetMisaligned.expect(false.B)
    d.io.out.bits.addrMisaligned.expect(false.B)
    d.io.out.bits.accessFault.expect(error.B)
    d.io.req.valid.expect(false.B)
    d.io.resp.ready.expect(false.B)
    d.io.in.ready.expect(false.B) // 输出交付当拍也不能接收新输入。
  }

  private def retire(d: MEMFast): Unit = {
    d.io.out.ready.poke(true.B)
    d.io.out.valid.expect(true.B)
    d.io.in.ready.expect(false.B)
    d.clock.step()
    d.io.out.valid.expect(false.B)
    d.io.req.valid.expect(false.B)
    d.io.resp.ready.expect(false.B)
    d.io.in.ready.expect(true.B)
  }

  test("LW 请求与响应同拍握手，正确处理普通写回、x0、关闭写回和访问错误") {
    simulate(new MEMFast) { d =>
      defaults(d)
      for ((rd, enabled, error) <- Seq((5, true, false), (0, true, false),
                                     (7, false, false), (9, true, true))) {
        drive(d, rd = rd, regWrite = enabled)
        accept(d)
        request(d)
        d.io.req.ready.poke(true.B)
        response(d, BigInt("89abcdef", 16), error)
        d.clock.step() // 本沿同时接收请求与响应，下一拍必须已有完成结果。
        d.io.resp.valid.poke(false.B)
        completed(d, if (error) 0 else BigInt("89abcdef", 16),
          regWrite = enabled && rd != 0 && !error, rd = rd, error = error)
        retire(d)
        d.io.req.ready.poke(false.B)
      }
    }
  }

  test("SW 同拍得到响应后只发出一次写请求，成功与错误都不写寄存器") {
    simulate(new MEMFast) { d =>
      defaults(d)
      for (error <- Seq(false, true)) {
        drive(d, write = true)
        accept(d)
        request(d, write = true)
        d.io.req.ready.poke(true.B)
        response(d, BigInt("ffffffff", 16), error)
        d.clock.step()
        d.io.resp.valid.poke(false.B)
        d.io.out.ready.poke(false.B)
        for (_ <- 0 until 3) {
          completed(d, 0, regWrite = false, error = error)
          d.clock.step()
        }
        retire(d)
        for (_ <- 0 until 2) {
          d.io.req.valid.expect(false.B)
          d.io.out.valid.expect(false.B)
          d.clock.step()
        }
        d.io.req.ready.poke(false.B)
      }
    }
  }

  test("固定种子混合请求背压、同拍响应和延迟响应，多笔读写保持顺序") {
    simulate(new MEMFast) { d =>
      defaults(d)
      val random = new scala.util.Random(20261014L)
      for (index <- 0 until 24) {
        val write = index % 3 == 0
        val addr = BigInt(0x2000 + 4 * index)
        val pc = BigInt(0x1000 + 4 * index)
        val store = BigInt(32, random)
        val loaded = BigInt(32, random)
        val rd = index % 32
        val enabled = index % 5 != 0
        val error = index % 7 == 0
        d.io.req.ready.poke(false.B)
        drive(d, write, addr, store, pc, rd, enabled)
        accept(d)
        for (_ <- 0 until random.nextInt(4)) {
          request(d, write, addr, store)
          d.io.resp.ready.expect(false.B)
          d.io.out.valid.expect(false.B)
          d.clock.step()
        }
        d.io.req.ready.poke(true.B)
        request(d, write, addr, store)
        if (index % 2 == 0) {
          response(d, loaded, error)
          d.clock.step()
        } else {
          d.io.resp.valid.poke(false.B)
          d.clock.step() // 请求先完成，再等待响应。
          for (_ <- 0 until 1 + random.nextInt(4)) {
            d.io.req.valid.expect(false.B)
            d.io.resp.ready.expect(true.B)
            d.io.in.ready.expect(false.B)
            d.io.out.valid.expect(false.B)
            d.clock.step()
          }
          response(d, loaded, error)
          d.clock.step()
        }
        d.io.resp.valid.poke(false.B)
        completed(d, if (write || error) 0 else loaded,
          regWrite = !write && enabled && rd != 0 && !error,
          pc = pc, rd = rd, error = error)
        retire(d)
      }
    }
  }

  test("请求未握手时不能吞响应，必须在请求实际被接收的当拍才开放响应 ready") {
    simulate(new MEMFast) { d =>
      defaults(d)
      d.io.resp.valid.poke(true.B)
      d.io.resp.bits.rdata.poke(77.U)
      d.io.resp.ready.expect(false.B) // Idle 中无请求，响应不能凭空被接收。
      drive(d)
      accept(d)
      for (_ <- 0 until 3) {
        request(d)
        d.io.req.ready.expect(false.B)
        d.io.resp.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        d.clock.step()
      }
      d.io.req.ready.poke(true.B)
      d.io.resp.ready.expect(true.B)
      d.clock.step()
      d.io.resp.valid.poke(false.B)
      completed(d, 77, regWrite = true)
      retire(d)
    }
  }

  test("flush 取消未发出的请求，即使请求和响应端都就绪也不能交付旧事务") {
    simulate(new MEMFast) { d =>
      defaults(d)
      drive(d, write = true)
      accept(d)
      request(d, write = true)
      d.io.req.ready.poke(true.B)
      d.io.resp.valid.poke(true.B)
      d.io.flush.poke(true.B)
      d.io.req.valid.expect(false.B)
      d.io.resp.ready.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.resp.valid.poke(false.B)
      d.io.req.valid.expect(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      drive(d, addr = 0x3000, pc = 0x2000)
      accept(d)
      request(d, addr = 0x3000)
      response(d, 99)
      d.clock.step()
      d.io.resp.valid.poke(false.B)
      completed(d, 99, regWrite = true, pc = 0x2000)
      retire(d)
    }
  }

  test("已发出请求的 flush 必须排空旧响应，撤销 flush 后也不能让旧结果复活") {
    simulate(new MEMFast) { d =>
      defaults(d)
      for (responseDuringFlush <- Seq(false, true)) {
        drive(d)
        accept(d)
        d.io.req.ready.poke(true.B)
        request(d)
        d.clock.step() // 请求已接收，响应尚未到达。
        d.io.flush.poke(true.B)
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        d.io.req.valid.expect(false.B)
        d.io.resp.ready.expect(true.B)
        if (responseDuringFlush) response(d, 123)
        d.clock.step()
        d.io.flush.poke(false.B)
        d.io.resp.valid.poke(false.B)
        if (!responseDuringFlush) {
          for (_ <- 0 until 3) {
            d.io.in.ready.expect(false.B)
            d.io.out.valid.expect(false.B)
            d.io.req.valid.expect(false.B)
            d.io.resp.ready.expect(true.B)
            d.clock.step()
          }
          response(d, 456, error = true)
          d.clock.step()
          d.io.resp.valid.poke(false.B)
        }
        d.io.in.ready.expect(true.B)
        d.io.out.valid.expect(false.B)
        d.io.resp.ready.expect(false.B)
        // 排空后再发一笔同拍完成的事务，旧响应不能污染它。
        drive(d, pc = 0x3000)
        accept(d)
        request(d)
        response(d, 789)
        d.clock.step()
        d.io.resp.valid.poke(false.B)
        completed(d, 789, regWrite = true, pc = 0x3000)
        retire(d)
      }
    }
  }

  test("同拍响应的结果在下游暂停时保持完整，不受后续输入与响应总线变化影响") {
    simulate(new MEMFast) { d =>
      defaults(d)
      d.io.out.ready.poke(false.B)
      drive(d, pc = 0x4000, rd = 11)
      accept(d)
      d.io.req.ready.poke(true.B)
      request(d)
      response(d, BigInt("cafebabe", 16))
      d.clock.step()
      d.io.resp.valid.poke(false.B)
      drive(d, write = true, addr = 0x9000, data = 55, pc = 0x5000, rd = 7)
      d.io.resp.bits.rdata.poke(88.U)
      d.io.resp.bits.error.poke(true.B)
      for (_ <- 0 until 3) {
        completed(d, BigInt("cafebabe", 16), regWrite = true, pc = 0x4000, rd = 11)
        d.clock.step()
      }
      // 后续输入保持 valid，但本次输出交付沿还不能接收它。
      retire(d)
      d.io.in.valid.poke(false.B)
      d.clock.step()
      d.io.req.valid.expect(false.B)
      d.io.out.valid.expect(false.B)
    }
  }

  test("非访存透传及本地异常直接交付，不发请求，并遵守冲突控制和异常优先级") {
    simulate(new MEMFast) { d =>
      defaults(d)
      // read, write, addr, inputIllegal, targetMisaligned, rd, regWrite
      val cases = Seq(
        (false, false, 0x2001, false, false, 5, true),
        (false, false, 0x2001, false, false, 0, true),
        (false, false, 0x2000, false, false, 7, false),
        (true, false, 0x2001, false, false, 5, true),
        (false, true, 0x2002, false, false, 5, true),
        (true, true, 0x2000, false, false, 5, true),
        (true, true, 0x2003, false, false, 5, true),
        (true, false, 0x2003, true, false, 5, true),
        (true, false, 0x2003, false, true, 5, true),
        (true, true, 0x2003, true, true, 5, true),
        (false, false, 0x2000, false, true, 5, true)
      )
      for (((read, write, addr, markedIllegal, target, rd, enabled), index) <- cases.zipWithIndex) {
        withClue(s"本地路径 case $index: ") {
          val pc = BigInt(0x6000 + 4 * index)
          val value = BigInt("81234567", 16)
          val illegal = markedIllegal || (read && write)
          val misaligned = !illegal && !target && (read || write) && (addr & 3) != 0
          val fault = illegal || target || misaligned
          drive(d, addr = addr, pc = pc, rd = rd, regWrite = enabled)
          d.io.in.bits.memRead.poke(read.B)
          d.io.in.bits.memWrite.poke(write.B)
          d.io.in.bits.result.poke(value.U)
          d.io.in.bits.illegal.poke(markedIllegal.B)
          d.io.in.bits.targetMisaligned.poke(target.B)
          d.io.req.ready.poke(true.B)
          accept(d)
          d.io.out.valid.expect(true.B)
          d.io.out.bits.pc.expect(pc.U)
          d.io.out.bits.inst.expect("h12345678".U)
          d.io.out.bits.rd.expect(rd.U)
          d.io.out.bits.result.expect((if (fault) BigInt(0) else value).U)
          d.io.out.bits.regWrite.expect((!fault && enabled && rd != 0).B)
          d.io.out.bits.illegal.expect(illegal.B)
          d.io.out.bits.targetMisaligned.expect(target.B)
          d.io.out.bits.addrMisaligned.expect(misaligned.B)
          d.io.out.bits.accessFault.expect(false.B)
          d.io.req.valid.expect(false.B)
          d.io.resp.ready.expect(false.B)
          retire(d)
        }
      }
    }
  }

  test("复位在空闲、请求待接受、等待响应和结果待交付时屏蔽全部通道并清空旧事务") {
    simulate(new MEMFast) { d =>
      defaults(d)
      for (phase <- Seq("Idle", "Send", "Wait", "Done")) {
        withClue(s"复位前阶段 $phase: ") {
          d.io.req.ready.poke(false.B)
          d.io.out.ready.poke(false.B)
          drive(d)
          if (phase != "Idle") accept(d)
          if (phase == "Wait" || phase == "Done") {
            d.io.req.ready.poke(true.B)
            request(d)
            d.clock.step()
          }
          if (phase == "Done") {
            response(d, 111)
            d.clock.step()
            d.io.resp.valid.poke(false.B)
            completed(d, 111, regWrite = true)
          }
          d.reset.poke(true.B)
          d.io.in.valid.poke(true.B)
          d.io.req.ready.poke(true.B)
          d.io.resp.valid.poke(true.B)
          d.io.out.ready.poke(true.B)
          d.io.in.ready.expect(false.B)
          d.io.req.valid.expect(false.B)
          d.io.resp.ready.expect(false.B)
          d.io.out.valid.expect(false.B)
          d.clock.step()
          // 外部内存按契约共同复位：旧请求及响应同步撤销。
          d.io.in.valid.poke(false.B)
          d.io.resp.valid.poke(false.B)
          d.reset.poke(false.B)
          d.io.in.ready.expect(true.B)
          d.io.req.valid.expect(false.B)
          d.io.resp.ready.expect(false.B)
          d.io.out.valid.expect(false.B)
          drive(d, pc = 0x7000)
          accept(d)
          request(d)
          response(d, 222)
          d.clock.step()
          d.io.resp.valid.poke(false.B)
          completed(d, 222, regWrite = true, pc = 0x7000)
          retire(d)
        }
      }
    }
  }

  test("结果等待交付时 flush 屏蔽输出并永久丢弃，普通结果与加载结果均不能复活") {
    simulate(new MEMFast) { d =>
      defaults(d)
      for (memory <- Seq(false, true)) {
        d.io.out.ready.poke(false.B)
        d.io.req.ready.poke(true.B)
        drive(d)
        d.io.in.bits.memRead.poke(memory.B)
        d.io.in.bits.result.poke(333.U)
        accept(d)
        if (memory) {
          request(d)
          response(d, 333)
          d.clock.step()
          d.io.resp.valid.poke(false.B)
        }
        completed(d, 333, regWrite = true)
        d.io.flush.poke(true.B)
        d.io.out.ready.poke(true.B)
        d.io.in.valid.poke(true.B)
        d.io.out.valid.expect(false.B)
        d.io.in.ready.expect(false.B)
        d.io.req.valid.expect(false.B)
        d.io.resp.ready.expect(false.B)
        d.clock.step()
        d.io.in.valid.poke(false.B)
        d.io.flush.poke(false.B)
        for (_ <- 0 until 2) {
          d.io.in.ready.expect(true.B)
          d.io.out.valid.expect(false.B)
          d.io.req.valid.expect(false.B)
          d.io.resp.ready.expect(false.B)
          d.clock.step()
        }
      }
    }
  }
}
