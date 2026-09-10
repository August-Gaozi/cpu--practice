import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 与 IFUSpec 一起运行：
// scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
// 测试只检查端口可见行为，不依赖内部 stepPending 的名称或具体写法。
class IFUStepSpec extends AnyFunSuite with ChiselSim {
  private val entry = BigInt("80000000", 16)
  private val nop = BigInt("00000013", 16)

  private def initialize(dut: IFU): Unit = {
    dut.io.halt.poke(true.B)
    dut.io.step.poke(false.B)
    dut.io.imemValid.poke(true.B)
    dut.io.imemInst.poke(nop.U)
    dut.io.out.ready.poke(true.B)
    dut.io.redirectValid.poke(false.B)
    dut.io.redirectPC.poke(0x100.U)
    // 驱动输入后再做一次明确复位，保证每个用例从无未完成请求开始。
    dut.reset.poke(true.B)
    dut.clock.step()
    dut.reset.poke(false.B)
  }

  private def expectPaused(dut: IFU, address: BigInt): Unit = {
    dut.io.out.valid.expect(false.B)
    dut.io.imemAddr.expect(address.U)
    dut.io.out.bits.pc.expect(address.U)
  }

  test("暂停且无请求时不交付，即使 ROM 和下游都已就绪") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      for (_ <- 0 until 4) {
        expectPaused(dut, entry)
        dut.clock.step()
      }
      expectPaused(dut, entry)
    }
  }

  test("单步请求可以同拍交付，完成后不会自动多取一条") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.step.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.pc.expect(entry.U)
      dut.io.out.bits.inst.expect(nop.U)
      dut.clock.step()
      dut.io.step.poke(false.B)
      expectPaused(dut, entry + 4)
      dut.clock.step(3)
      expectPaused(dut, entry + 4)
      // 再来一个独立脉冲，才允许继续交付下一条。
      dut.io.step.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.clock.step()
      dut.io.step.poke(false.B)
      expectPaused(dut, entry + 8)
    }
  }

  test("一拍请求经过 ROM 等待和下游暂停后仍只交付一次") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.clock.step() // 对应题目时序表的第 0 拍。
      dut.io.step.poke(true.B)
      dut.io.imemValid.poke(false.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.step.poke(false.B)
      dut.clock.step(3)
      dut.io.imemAddr.expect(entry.U)
      dut.io.out.valid.expect(false.B)

      dut.io.imemValid.poke(true.B)
      dut.io.out.ready.poke(false.B)
      dut.io.out.valid.expect(true.B)
      dut.clock.step(3)
      dut.io.imemAddr.expect(entry.U)
      dut.io.out.bits.inst.expect(nop.U)
      dut.io.out.ready.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.clock.step()
      expectPaused(dut, entry + 4)
      dut.clock.step(3)
      expectPaused(dut, entry + 4)
    }
  }

  test("等待期间的重复请求和交付当拍的新请求都合并，不额外排队") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.out.ready.poke(false.B)
      for (_ <- 0 until 2) {
        dut.io.step.poke(true.B)
        dut.clock.step()
        dut.io.step.poke(false.B)
        dut.clock.step()
      }
      dut.io.imemAddr.expect(entry.U)
      dut.io.out.valid.expect(true.B)
      dut.io.step.poke(true.B)
      dut.io.out.ready.poke(true.B)
      dut.clock.step()
      dut.io.step.poke(false.B)
      expectPaused(dut, entry + 4)
      dut.clock.step(3)
      expectPaused(dut, entry + 4)
    }
  }

  test("等待中的请求被重定向取消，目标地址需要新的单步请求") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.out.ready.poke(false.B)
      dut.io.step.poke(true.B)
      dut.clock.step()
      dut.io.step.poke(false.B)
      dut.io.imemValid.poke(false.B)
      dut.io.redirectValid.poke(true.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.imemAddr.expect(0x100.U)
      dut.io.redirectPC.poke(0x200.U) // 连续重定向采用最新目标。
      dut.clock.step()
      dut.io.redirectValid.poke(false.B)
      dut.io.imemValid.poke(true.B)
      dut.io.out.ready.poke(true.B)
      expectPaused(dut, 0x200)
      dut.clock.step(3)
      expectPaused(dut, 0x200)
      dut.io.step.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.pc.expect(0x200.U)
      dut.clock.step()
      dut.io.step.poke(false.B)
      expectPaused(dut, 0x204)
    }
  }

  test("重定向与新 step 同拍时不交付，也不保留这次新请求") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.step.poke(true.B)
      dut.io.redirectValid.poke(true.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.step.poke(false.B)
      dut.io.redirectValid.poke(false.B)
      expectPaused(dut, 0x100)
      dut.clock.step(3)
      expectPaused(dut, 0x100)
    }
  }

  // 两种等待分别检查，防止把“解除暂停”错误地绑定到某一种交付条件上。
  for ((reason, memoryValid, downstreamReady) <- Seq(
    ("下游暂停", true, false),
    ("ROM 未就绪", false, true)
  )) {
    test(s"解除暂停时即使$reason，也必须清除原来的单步请求") {
      simulate(new IFU()) { dut =>
        initialize(dut)
        dut.io.imemValid.poke(memoryValid.B)
        dut.io.out.ready.poke(downstreamReady.B)
        dut.io.step.poke(true.B)
        dut.clock.step()
        dut.io.step.poke(false.B)
        dut.io.halt.poke(false.B)
        dut.clock.step() // 正常模式，但没有 fire，也必须清除旧请求。
        dut.io.halt.poke(true.B)
        dut.io.imemValid.poke(true.B)
        dut.io.out.ready.poke(true.B)
        expectPaused(dut, entry)
        dut.clock.step(2)
        expectPaused(dut, entry)
      }
    }

    test(s"正常模式下即使$reason，也必须忽略 step，不能带入下次暂停") {
      simulate(new IFU()) { dut =>
        initialize(dut)
        dut.io.halt.poke(false.B)
        dut.io.imemValid.poke(memoryValid.B)
        dut.io.out.ready.poke(downstreamReady.B)
        dut.io.step.poke(true.B)
        dut.clock.step() // step 出现在正常模式，应被忽略。
        dut.io.step.poke(false.B)
        dut.io.halt.poke(true.B)
        dut.io.imemValid.poke(true.B)
        dut.io.out.ready.poke(true.B)
        expectPaused(dut, entry)
        dut.clock.step(2)
        expectPaused(dut, entry)
      }
    }
  }

  test("正常模式连续交付，step 脉冲不改变取指进度") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.halt.poke(false.B)
      for (index <- 0 until 6) {
        dut.io.step.poke((index % 2 == 0).B)
        dut.io.out.valid.expect(true.B)
        dut.io.out.bits.pc.expect((entry + index * 4).U)
        dut.clock.step()
      }
      dut.io.halt.poke(true.B)
      dut.io.step.poke(false.B)
      expectPaused(dut, entry + 24)
    }
  }

  test("复位取消等待请求，并优先于同拍的重定向和新 step") {
    simulate(new IFU()) { dut =>
      initialize(dut)
      dut.io.step.poke(true.B)
      dut.clock.step() // 先前进一步，确保后面的入口检查不是碰巧相等。
      dut.io.step.poke(false.B)
      dut.clock.step()
      dut.io.out.ready.poke(false.B)
      dut.io.step.poke(true.B)
      dut.clock.step() // 留下一次等待中的请求。
      dut.io.step.poke(false.B)
      dut.clock.step()

      dut.reset.poke(true.B)
      dut.io.redirectValid.poke(true.B)
      dut.io.step.poke(true.B)
      dut.io.out.ready.poke(true.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.imemAddr.expect(entry.U)
      dut.reset.poke(false.B)
      dut.io.redirectValid.poke(false.B)
      dut.io.step.poke(false.B)
      expectPaused(dut, entry)
      dut.clock.step(3)
      expectPaused(dut, entry)
    }
  }
}
