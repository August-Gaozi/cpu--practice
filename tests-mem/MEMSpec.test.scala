//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 只检查公开接口。基础题约定 Idle/Send/Wait/Done，不接受同拍请求响应。
class MEMSpec extends AnyFunSuite with ChiselSim {
  private val mask = (BigInt(1) << 32) - 1
  private def word(n: BigInt): BigInt = n & mask
  private case class Packet(
    pc: BigInt = 0x1000, inst: BigInt = BigInt("12345678", 16), rd: Int = 5,
    result: BigInt = BigInt("76543210", 16), addr: BigInt = 0x2000,
    data: BigInt = BigInt("deadbeef", 16), regWrite: Boolean = true,
    read: Boolean = false, write: Boolean = false,
    illegal: Boolean = false, targetMisaligned: Boolean = false
  )

  private def drive(d: MEM, p: Packet, valid: Boolean = true): Unit = {
    d.io.in.valid.poke(valid.B)
    d.io.in.bits.pc.poke(word(p.pc).U)
    d.io.in.bits.inst.poke(word(p.inst).U)
    d.io.in.bits.rd.poke(p.rd.U)
    d.io.in.bits.result.poke(word(p.result).U)
    d.io.in.bits.memAddr.poke(word(p.addr).U)
    d.io.in.bits.storeData.poke(word(p.data).U)
    d.io.in.bits.regWrite.poke(p.regWrite.B)
    d.io.in.bits.memRead.poke(p.read.B)
    d.io.in.bits.memWrite.poke(p.write.B)
    d.io.in.bits.illegal.poke(p.illegal.B)
    d.io.in.bits.targetMisaligned.poke(p.targetMisaligned.B)
  }

  private def start(d: MEM): Unit = {
    drive(d, Packet(), valid = false)
    d.io.flush.poke(false.B)
    d.io.out.ready.poke(false.B)
    d.io.req.ready.poke(false.B)
    d.io.resp.valid.poke(false.B)
    d.io.resp.bits.rdata.poke(0.U)
    d.io.resp.bits.error.poke(false.B)
  }

  private def noBus(d: MEM): Unit = {
    d.io.req.valid.expect(false.B)
    d.io.resp.ready.expect(false.B)
  }

  private def accept(d: MEM, p: Packet): Unit = {
    drive(d, p)
    d.io.in.ready.expect(true.B)
    d.io.out.valid.expect(false.B)
    noBus(d) // 接收输入当拍不能直接发请求或输出。
    d.clock.step()
    d.io.in.valid.poke(false.B)
  }

  private def request(d: MEM, p: Packet): Unit = {
    d.io.req.valid.expect(true.B)
    d.io.req.bits.addr.expect(word(p.addr).U)
    d.io.req.bits.write.expect(p.write.B)
    d.io.req.bits.wdata.expect((if (p.write) word(p.data) else BigInt(0)).U)
    d.io.req.bits.wmask.expect((if (p.write) 15 else 0).U)
    d.io.in.ready.expect(false.B)
    d.io.out.valid.expect(false.B)
    d.io.resp.ready.expect(false.B)
  }

  private def send(d: MEM, p: Packet): Unit = {
    request(d, p)
    d.io.req.ready.poke(true.B)
    d.io.resp.ready.expect(false.B) // req.fire 当拍仍不能接受响应。
    d.clock.step()
    d.io.req.ready.poke(false.B)
    d.io.req.valid.expect(false.B)
    d.io.resp.ready.expect(true.B)
    d.io.in.ready.expect(false.B)
    d.io.out.valid.expect(false.B)
  }

  private def respond(d: MEM, data: BigInt, error: Boolean = false): Unit = {
    d.io.resp.bits.rdata.poke(word(data).U)
    d.io.resp.bits.error.poke(error.B)
    d.io.resp.valid.poke(true.B)
    d.io.resp.ready.expect(true.B)
    d.io.out.valid.expect(false.B) // 响应也先保存，下一周期才输出。
    d.clock.step()
    d.io.resp.valid.poke(false.B)
    d.io.out.valid.expect(true.B)
    d.io.in.ready.expect(false.B)
    noBus(d)
  }

  private def check(d: MEM, p: Packet, result: BigInt, regWrite: Boolean,
                    illegal: Boolean = false, targetMisaligned: Boolean = false,
                    addrMisaligned: Boolean = false, accessFault: Boolean = false): Unit = {
    d.io.out.valid.expect(true.B)
    d.io.out.bits.pc.expect(word(p.pc).U)
    d.io.out.bits.inst.expect(word(p.inst).U)
    d.io.out.bits.rd.expect(p.rd.U)
    d.io.out.bits.result.expect(word(result).U)
    d.io.out.bits.regWrite.expect(regWrite.B)
    d.io.out.bits.illegal.expect(illegal.B)
    d.io.out.bits.targetMisaligned.expect(targetMisaligned.B)
    d.io.out.bits.addrMisaligned.expect(addrMisaligned.B)
    d.io.out.bits.accessFault.expect(accessFault.B)
  }

  private def finish(d: MEM): Unit = {
    d.io.out.valid.expect(true.B)
    d.io.in.ready.expect(false.B) // 基础题不允许输出交付当拍接收替换。
    noBus(d)
    d.io.out.ready.poke(true.B)
    d.io.in.ready.expect(false.B)
    d.clock.step()
    d.io.out.ready.poke(false.B)
    d.io.out.valid.expect(false.B)
    d.io.in.ready.expect(true.B)
    noBus(d)
  }

  test("非访存包下一周期输出，背压时完整保持，忽略无关地址和原始指令编码") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(inst = BigInt("ffffffff", 16), addr = 0x2003)
      accept(d, p)
      drive(d, Packet(pc = 0x9000, read = true), valid = false)
      for (_ <- 0 until 3) {
        check(d, p, p.result, regWrite = true)
        d.io.in.ready.expect(false.B)
        noBus(d)
        d.clock.step()
      }
      finish(d)
    }
  }

  test("LW 保存请求地址与指令元数据，请求等待和响应等待期间不重复发送") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(pc = 0x1010, rd = 9, read = true, addr = BigInt("fffffffc", 16))
      accept(d, p)
      drive(d, Packet(pc = 0x9990, write = true, addr = 0x3000), valid = false)
      for (_ <- 0 until 3) {
        request(d, p)
        d.clock.step()
      }
      send(d, p)
      d.io.req.ready.poke(true.B)
      for (_ <- 0 until 3) {
        d.io.req.valid.expect(false.B)
        d.io.resp.ready.expect(true.B)
        d.io.out.valid.expect(false.B)
        d.io.in.ready.expect(false.B)
        d.clock.step()
      }
      respond(d, BigInt("89abcdef", 16))
      for (_ <- 0 until 3) {
        check(d, p, BigInt("89abcdef", 16), regWrite = true)
        noBus(d)
        d.clock.step()
      }
      finish(d)
    }
  }

  test("SW 输出四字节写掩码和存储数据，必须等待写响应且强制关闭寄存器写回") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(write = true, regWrite = true, addr = 0x2400, data = BigInt("fedcba98", 16))
      accept(d, p)
      send(d, p)
      for (_ <- 0 until 4) {
        d.io.out.valid.expect(false.B)
        d.io.req.valid.expect(false.B)
        d.io.resp.ready.expect(true.B)
        d.clock.step()
      }
      respond(d, BigInt("ffffffff", 16)) // 写响应的数据不能被当作写回结果。
      check(d, p, 0, regWrite = false)
      finish(d)
    }
  }

  test("请求响应输出具有独立交付周期，只有 Wait 可接收响应，Done 不接受替换") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(read = true)
      noBus(d)
      d.io.req.ready.poke(true.B)
      d.io.out.ready.poke(true.B)
      accept(d, p)
      request(d, p)
      d.clock.step() // 这一沿只完成 req.fire。
      d.io.req.valid.expect(false.B)
      d.io.resp.ready.expect(true.B)
      d.io.out.valid.expect(false.B)
      respond(d, 42)
      val next = Packet(pc = 0x1004, result = 99)
      drive(d, next)
      check(d, p, 42, regWrite = true)
      d.io.in.ready.expect(false.B)
      noBus(d)
      d.clock.step() // 只交付 p；next 继续保持，尚未接收。
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      noBus(d)
      d.clock.step() // 下一沿才接收 next。
      d.io.in.valid.poke(false.B)
      check(d, next, 99, regWrite = true)
      finish(d)
    }
  }

  test("上游故障和同时读写均生成本地故障包，保留元数据与已有标记且不发请求") {
    simulate(new MEM) { d =>
      start(d)
      val cases = Seq(
        (Packet(read = true, illegal = true, addr = 0x2001), true, false),
        (Packet(write = true, targetMisaligned = true, addr = 0x2002), false, true),
        (Packet(read = true, write = true, addr = 0x2003), true, false),
        (Packet(read = true, illegal = true, targetMisaligned = true, addr = 0x2001), true, true),
        (Packet(illegal = true), true, false)
      )
      for ((p, illegal, target) <- cases) {
        accept(d, p)
        check(d, p, 0, regWrite = false, illegal = illegal, targetMisaligned = target)
        noBus(d)
        finish(d)
      }
    }
  }

  test("LW 和 SW 的三个非零地址低位均报未对齐，不能清低位后偷偷访存") {
    simulate(new MEM) { d =>
      start(d)
      for (store <- Seq(false, true); offset <- 1 to 3) {
        val p = Packet(read = !store, write = store, addr = 0x2000 + offset)
        accept(d, p)
        check(d, p, 0, regWrite = false, addrMisaligned = true)
        noBus(d)
        finish(d)
      }
    }
  }

  test("读写响应错误均产生 accessFault，结果清零且禁止写寄存器") {
    simulate(new MEM) { d =>
      start(d)
      for (store <- Seq(false, true)) {
        val p = Packet(read = !store, write = store)
        accept(d, p)
        send(d, p)
        respond(d, BigInt("bad0bad0", 16), error = true)
        check(d, p, 0, regWrite = false, accessFault = true)
        finish(d)
      }
    }
  }

  test("访问错误之后的本地故障包不继承旧响应错误或加载数据") {
    simulate(new MEM) { d =>
      start(d)
      val cases = Seq(
        (Packet(pc = 0x7100, read = true, illegal = true, addr = 0x2001), true, false, false),
        (Packet(pc = 0x7104, write = true, targetMisaligned = true, addr = 0x2002), false, true, false),
        (Packet(pc = 0x7108, read = true, addr = 0x2003), false, false, true),
        (Packet(pc = 0x710c, read = true, write = true, addr = 0x2001), true, false, false)
      )
      for (((next, illegal, target, misaligned), index) <- cases.zipWithIndex) {
        // 每次都先完成一笔有错误的访问，故意留下非零 rdata 和 error=true。
        val old = Packet(pc = 0x7000 + 4 * index, rd = 12,
          read = index % 2 == 0, write = index % 2 != 0)
        accept(d, old)
        send(d, old)
        respond(d, BigInt("bad0bad0", 16), error = true)
        check(d, old, 0, regWrite = false, accessFault = true)
        finish(d)

        // 下一条不访问内存，因此不能把旧响应或无效响应总线当作自己的错误。
        accept(d, next)
        for (_ <- 0 until 2) {
          check(d, next, 0, regWrite = false, illegal = illegal,
            targetMisaligned = target, addrMisaligned = misaligned, accessFault = false)
          noBus(d)
          d.clock.step()
        }
        finish(d)
      }
    }
  }

  test("x0 和关闭写回只抑制寄存器更新，LW 仍发请求并保留加载值或访问故障") {
    simulate(new MEM) { d =>
      start(d)
      for (p <- Seq(Packet(rd = 0), Packet(regWrite = false))) {
        accept(d, p)
        check(d, p, p.result, regWrite = false)
        finish(d)
      }
      for ((p, error) <- Seq(
        (Packet(read = true, rd = 0, regWrite = true), false),
        (Packet(read = true, regWrite = false), false),
        (Packet(read = true, rd = 0), true)
      )) {
        accept(d, p)
        send(d, p)
        respond(d, 123, error)
        check(d, p, if (error) 0 else 123, regWrite = false, accessFault = error)
        finish(d)
      }
    }
  }

  test("Idle 的 flush 屏蔽输入，解除后不会出现未接收的幽灵包") {
    simulate(new MEM) { d =>
      start(d)
      drive(d, Packet(write = true))
      d.io.flush.poke(true.B)
      d.io.req.ready.poke(true.B)
      d.io.out.ready.poke(true.B)
      for (_ <- 0 until 2) {
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        noBus(d)
        d.clock.step()
      }
      d.io.flush.poke(false.B)
      d.io.in.valid.poke(false.B) // 被 flush 的输入由顶层撤销。
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(false.B)
      noBus(d)
      d.clock.step()
      d.io.out.valid.expect(false.B)
      noBus(d)
    }
  }

  test("Send 的 flush 撤销尚未被接受的请求，即使同拍 req.ready 为真也不发送") {
    simulate(new MEM) { d =>
      start(d)
      val old = Packet(write = true)
      accept(d, old)
      request(d, old)
      d.clock.step() // 请求尚未被接受。
      d.io.flush.poke(true.B)
      d.io.req.ready.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      noBus(d)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(false.B)
      noBus(d)
      val next = Packet(pc = 0x3000, read = true, addr = 0x4000)
      accept(d, next)
      send(d, next)
      respond(d, 77)
      check(d, next, 77, regWrite = true)
      finish(d)
    }
  }

  test("Done 的 flush 取消待交付结果，解除后缓存结果不复活") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(read = true)
      accept(d, p)
      send(d, p)
      respond(d, 88)
      check(d, p, 88, regWrite = true)
      d.io.flush.poke(true.B)
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      noBus(d)
      d.clock.step()
      d.io.flush.poke(false.B)
      for (_ <- 0 until 2) {
        d.io.out.valid.expect(false.B)
        d.io.in.ready.expect(true.B)
        noBus(d)
        d.clock.step()
      }
    }
  }

  test("Wait 的 flush 记住取消，解除后仍排空旧响应，再接收新指令") {
    simulate(new MEM) { d =>
      start(d)
      val old = Packet(read = true)
      accept(d, old)
      send(d, old)
      val next = Packet(pc = 0x5000, result = 456)
      drive(d, next)
      d.io.flush.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      d.io.req.valid.expect(false.B)
      d.io.resp.ready.expect(true.B) // 已接受请求不可直接遗忘，必须接走旧响应。
      d.clock.step()
      d.io.flush.poke(false.B)
      for (_ <- 0 until 3) {
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        d.io.req.valid.expect(false.B)
        d.io.resp.ready.expect(true.B)
        d.clock.step()
      }
      d.io.resp.bits.rdata.poke(123.U)
      d.io.resp.bits.error.poke(true.B)
      d.io.resp.valid.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      d.io.resp.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      noBus(d)
      d.clock.step() // next 一直保持到这里才真正输入交付。
      d.io.in.valid.poke(false.B)
      check(d, next, 456, regWrite = true)
      finish(d)
    }
  }

  test("Wait 中 flush 与写响应同拍到达时排空并丢弃完成包，不重发已接受的 SW") {
    simulate(new MEM) { d =>
      start(d)
      val p = Packet(write = true)
      accept(d, p)
      send(d, p) // 存储器已接受 SW；flush 不能撤销这个外部事件。
      d.io.flush.poke(true.B)
      d.io.req.ready.poke(true.B)
      d.io.out.ready.poke(true.B)
      d.io.resp.valid.poke(true.B)
      d.io.resp.bits.rdata.poke(0.U)
      d.io.resp.bits.error.poke(false.B)
      d.io.resp.ready.expect(true.B)
      d.io.req.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.resp.valid.poke(false.B)
      for (_ <- 0 until 3) {
        d.io.in.ready.expect(true.B)
        d.io.out.valid.expect(false.B)
        noBus(d)
        d.clock.step()
      }
    }
  }

  test("各状态复位均屏蔽四个接口并清空，复位总线后旧请求和结果不会重现") {
    simulate(new MEM) { d =>
      for (state <- Seq("Idle", "Send", "Wait", "Done")) {
        start(d)
        val p = Packet(read = true)
        state match {
          case "Send" => accept(d, p)
          case "Wait" => accept(d, p); send(d, p)
          case "Done" => accept(d, p); send(d, p); respond(d, 55)
          case _ => ()
        }
        d.reset.poke(true.B)
        drive(d, Packet(write = true))
        d.io.req.ready.poke(true.B)
        d.io.out.ready.poke(true.B)
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(false.B)
        noBus(d) // 与 flush 不同，reset 在 Wait 也必须关闭 resp.ready。
        d.clock.step()
        // 本测试连同总线一起复位，不会在复位后再发送旧请求的迟到响应。
        d.io.in.valid.poke(false.B)
        d.io.resp.valid.poke(false.B)
        d.reset.poke(false.B)
        d.io.in.ready.expect(true.B)
        d.io.out.valid.expect(false.B)
        noBus(d)
        d.clock.step()
      }
    }
  }

  test("连续混合普通指令 LW SW 及访问错误，在不同等待长度下保持结果归属且无残留") {
    simulate(new MEM) { d =>
      start(d)
      for (n <- 0 until 18) {
        val kind = n % 3
        val p = Packet(pc = 0x6000 + 4 * n, inst = BigInt("abcdef00", 16) + n,
          rd = n % 8, result = 100 + n, addr = 0x8000 + 4 * n, data = 200 + n,
          read = kind == 1, write = kind == 2, regWrite = n % 4 != 0)
        accept(d, p)
        val error = kind != 0 && n % 5 == 0
        val loaded = BigInt("80000000", 16) + n
        if (kind != 0) {
          for (_ <- 0 until n % 3) {
            request(d, p)
            d.clock.step()
          }
          send(d, p)
          for (_ <- 0 until (n + 1) % 4) {
            d.io.req.valid.expect(false.B)
            d.io.out.valid.expect(false.B)
            d.io.resp.ready.expect(true.B)
            d.clock.step()
          }
          respond(d, loaded, error)
        }
        val expectedResult = if (error || kind == 2) BigInt(0) else if (kind == 1) loaded else p.result
        val expectedWrite = !error && kind != 2 && p.regWrite && p.rd != 0
        for (_ <- 0 to n % 3) {
          check(d, p, expectedResult, expectedWrite, accessFault = error)
          noBus(d)
          d.clock.step()
        }
        finish(d)
      }
    }
  }
}
