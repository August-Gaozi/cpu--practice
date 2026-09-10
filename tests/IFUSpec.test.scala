//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import _root_.circt.stage.ChiselStage
import org.scalatest.funsuite.AnyFunSuite

// 运行：scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
// 这里由测试代码扮演组合 ROM，在检查输出前提供当前地址对应的数据。
class IFUSpec extends AnyFunSuite with ChiselSim {
  private val entry = BigInt("80000000", 16)
  private val nop = BigInt("00000013", 16)

  private def defaults(dut: IFU): Unit = {
    // 基础测试使用正常运行模式，显式驱动新增加的两个输入。
    dut.io.halt.poke(false.B)
    dut.io.step.poke(false.B)
    dut.io.imemInst.poke(nop.U)
    dut.io.imemValid.poke(true.B)
    dut.io.redirectValid.poke(false.B)
    dut.io.redirectPC.poke(0.U)
    dut.io.out.ready.poke(true.B)
  }

  // 这两个测试检查生成电路时的 Scala 参数约束，无需运行硬件仿真。
  test("拒绝超出 32 位无符号地址范围的入口") {
    for (bad <- Seq(BigInt(-4), BigInt(1) << 32)) {
      intercept[IllegalArgumentException] {
        ChiselStage.emitCHIRRTL(new IFU(resetVector = bad))
      }
    }
  }

  test("拒绝最低两位非零的入口") {
    for (offset <- 1 to 3) {
      intercept[IllegalArgumentException] {
        ChiselStage.emitCHIRRTL(new IFU(resetVector = entry + offset))
      }
    }
  }

  test("复位到入口，接收后每拍前进 4 字节，并保持 PC 与指令对应") {
    simulate(new IFU()) { dut =>
      defaults(dut)
      val instructions = Seq(BigInt("00100093", 16), BigInt("00200113", 16), nop)
      for ((inst, index) <- instructions.zipWithIndex) {
        val address = entry + index * 4
        dut.io.imemAddr.expect(address.U)
        dut.io.imemInst.poke(inst.U)
        dut.io.out.valid.expect(true.B)
        dut.io.out.bits.pc.expect(address.U)
        dut.io.out.bits.inst.expect(inst.U)
        dut.clock.step()
      }
      dut.io.imemAddr.expect((entry + 12).U)
      dut.reset.poke(true.B)
      dut.io.redirectValid.poke(true.B)
      dut.io.redirectPC.poke(0x100.U)
      dut.io.out.valid.expect(false.B)
      dut.clock.step()
      dut.io.imemAddr.expect(entry.U) // 复位优先于跳转。
    }
  }

  test("下游暂停或 ROM 未就绪时保持 PC，恢复后不跳过指令") {
    simulate(new IFU()) { dut =>
      defaults(dut)
      dut.io.out.ready.poke(false.B)
      dut.clock.step(4)
      dut.io.imemAddr.expect(entry.U)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.pc.expect(entry.U)
      dut.io.out.bits.inst.expect(nop.U)

      dut.io.imemValid.poke(false.B)
      dut.io.out.ready.poke(true.B)
      dut.io.out.valid.expect(false.B)
      dut.clock.step(3)
      dut.io.imemAddr.expect(entry.U)

      dut.io.imemValid.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.clock.step()
      dut.io.imemAddr.expect((entry + 4).U)
    }
  }

  test("跳转屏蔽旧指令，暂停时仍更新目标，并从最新目标恢复") {
    simulate(new IFU()) { dut =>
      defaults(dut)
      dut.io.redirectValid.poke(true.B)
      dut.io.redirectPC.poke(0x100.U)
      dut.io.out.valid.expect(false.B) // ready=true 也不能交付旧路径指令。
      dut.clock.step()
      dut.io.imemAddr.expect(0x100.U)

      dut.io.out.ready.poke(false.B)
      dut.io.imemValid.poke(false.B)
      dut.io.redirectPC.poke(0x200.U) // 连续重定向，后一个目标生效。
      dut.clock.step()
      dut.io.imemAddr.expect(0x200.U)
      dut.io.redirectValid.poke(false.B)
      dut.clock.step(3)
      dut.io.imemAddr.expect(0x200.U)

      dut.io.imemInst.poke(BigInt("00300193", 16).U)
      dut.io.imemValid.poke(true.B)
      dut.io.out.ready.poke(true.B)
      dut.io.out.valid.expect(true.B)
      dut.io.out.bits.pc.expect(0x200.U)
      dut.io.out.bits.inst.expect(BigInt("00300193", 16).U)
      dut.clock.step()
      dut.io.imemAddr.expect(0x204.U)
    }
  }

  test("支持自定义入口和 32 位 PC 回绕") {
    simulate(new IFU(resetVector = BigInt("fffffffc", 16))) { dut =>
      defaults(dut)
      dut.io.imemAddr.expect(BigInt("fffffffc", 16).U)
      dut.clock.step()
      dut.io.imemAddr.expect(0.U)
    }
  }
}
