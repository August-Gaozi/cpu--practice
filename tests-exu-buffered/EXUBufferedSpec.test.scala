//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

class EXUBufferedSpec extends AnyFunSuite with ChiselSim {
  private def drive(d: EXUBuffered, op: Int = 1, a: Int = 2, b: Int = 3,
                    pc: Int = 0x1000, imm: Int = 16): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.in.bits.pc.poke(pc.U)
    d.io.in.bits.inst.poke("h12345678".U)
    d.io.in.bits.rs1.poke(1.U)
    d.io.in.bits.rs2.poke(2.U)
    d.io.in.bits.rd.poke(5.U)
    d.io.in.bits.src1.poke(a.U)
    d.io.in.bits.src2.poke(b.U)
    d.io.in.bits.imm.poke(imm.U)
    d.io.in.bits.op.poke(op.U)
    d.io.in.bits.usesRs1.poke((op == 1).B)
    d.io.in.bits.usesRs2.poke((op == 1).B)
    d.io.in.bits.regWrite.poke(true.B)
    d.io.in.bits.memRead.poke(false.B)
    d.io.in.bits.memWrite.poke(false.B)
    d.io.in.bits.illegal.poke(false.B)
  }
  private def start(d: EXUBuffered): Unit = {
    d.io.flush.poke(false.B)
    d.io.out.ready.poke(false.B)
    drive(d)
  }

  test("空缓存可在下游暂停时接收，结果到下一拍才有效") {
    simulate(new EXUBuffered) { d =>
      start(d)
      d.io.in.ready.expect(true.B)
      d.io.out.valid.expect(false.B)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.out.bits.result.expect(5.U)
      d.io.out.bits.pc.expect(0x1000.U)
      d.io.in.ready.expect(false.B)
      d.io.out.ready.poke(true.B)
      d.clock.step()
      d.io.out.valid.expect(false.B)
    }
  }

  test("满且被背压时保存完整结果，不受新输入变化影响") {
    simulate(new EXUBuffered) { d =>
      start(d)
      d.clock.step()
      drive(d,op=9,pc=0x2000)
      for (_ <- 0 until 3) {
        d.io.in.ready.expect(false.B)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.pc.expect(0x1000.U)
        d.io.out.bits.result.expect(5.U)
        d.io.out.bits.regWrite.expect(true.B)
        d.io.redirectValid.expect(false.B)
        d.clock.step()
      }
    }
  }

  test("普通指令交付同拍接收替换，填满后每拍可交付一条") {
    simulate(new EXUBuffered) { d =>
      start(d)
      d.io.out.ready.poke(true.B)
      d.clock.step()
      for (n <- 1 to 5) {
        drive(d,a=n+2,b=3,pc=0x1000+4*n)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        d.io.out.bits.pc.expect((0x1000+4*(n-1)).U)
        d.io.out.bits.result.expect((n+4).U)
        d.clock.step()
      }
      d.io.in.valid.poke(false.B)
      d.io.out.bits.result.expect(10.U)
      d.clock.step()
      d.io.out.valid.expect(false.B)
    }
  }

  test("跳转先缓存，等待下游时不重定向，交付时只通知一次") {
    simulate(new EXUBuffered) { d =>
      start(d)
      drive(d,op=9)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step(2)
      d.io.out.ready.poke(true.B)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x1010.U)
      d.io.out.bits.result.expect(0x1004.U)
      d.clock.step()
      d.io.redirectValid.expect(false.B)
      d.io.redirectPC.expect(0.U)
      d.io.out.valid.expect(false.B)
    }
  }

  test("旧跳转交付时禁止同时收下年轻指令，目标路径下一拍可进入") {
    simulate(new EXUBuffered) { d =>
      start(d)
      drive(d,op=9)
      d.clock.step()
      drive(d,pc=0x1004) // 来自顺序路径，应被上游冲刷。
      d.io.out.ready.poke(true.B)
      d.io.redirectValid.expect(true.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      drive(d,pc=0x1010,a=8,b=9) // 顶层冲刷后提供目标路径。
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      d.clock.step()
      d.io.in.valid.poke(false.B)
      d.io.out.bits.pc.expect(0x1010.U)
      d.io.out.bits.result.expect(17.U)
    }
  }

  test("flush 当拍屏蔽输入输出及跳转，时钟沿清空待交付缓存") {
    simulate(new EXUBuffered) { d =>
      start(d)
      drive(d,op=9)
      d.clock.step()
      d.io.out.ready.poke(true.B)
      d.io.flush.poke(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.valid.expect(false.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.redirectValid.expect(false.B)
      d.io.in.ready.expect(true.B)
    }
  }

  test("复位清除已缓存跳转，解除复位后不会重新出现") {
    simulate(new EXUBuffered) { d =>
      start(d)
      drive(d,op=9)
      d.clock.step()
      d.reset.poke(true.B)
      d.io.out.ready.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.reset.poke(false.B)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.redirectValid.expect(false.B)
    }
  }

  test("异常标记随结果一起缓存，未对齐跳转不产生 redirect") {
    simulate(new EXUBuffered) { d =>
      start(d)
      drive(d,op=9,imm=2)
      d.clock.step()
      drive(d,op=1)
      d.io.in.valid.poke(false.B)
      d.io.out.bits.targetMisaligned.expect(true.B)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.result.expect(0.U)
      d.io.out.ready.poke(true.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.io.out.valid.expect(false.B)
    }
  }
}
