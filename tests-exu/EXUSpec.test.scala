//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 测试只检查公开端口，EXU 内部可以用 switch、when 或其他等价结构。
class EXUSpec extends AnyFunSuite with ChiselSim {
  private val mask = (BigInt(1) << 32) - 1
  private def word(n: BigInt): BigInt = n & mask
  private def drive(d: EXU, op: Int, a: BigInt = 0, b: BigInt = 0,
                    imm: BigInt = 0, pc: BigInt = 0x1000, rd: Int = 5): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.out.ready.poke(true.B)
    d.io.flush.poke(false.B)
    d.io.in.bits.pc.poke(word(pc).U)
    d.io.in.bits.inst.poke("h12345678".U) // 元数据，不是供 EXU 再次译码的输入。
    d.io.in.bits.rs1.poke(1.U)
    d.io.in.bits.rs2.poke(2.U)
    d.io.in.bits.rd.poke(rd.U)
    d.io.in.bits.src1.poke(word(a).U)
    d.io.in.bits.src2.poke(word(b).U)
    d.io.in.bits.imm.poke(word(imm).U)
    d.io.in.bits.op.poke(op.U)
    d.io.in.bits.usesRs1.poke(Set(1,2,3,4,5,6,10).contains(op).B)
    d.io.in.bits.usesRs2.poke(Set(1,2,5,6).contains(op).B)
    d.io.in.bits.regWrite.poke((Set(1,2,3,4,7,8,9,10).contains(op) && rd != 0).B)
    d.io.in.bits.memRead.poke((op == 4).B)
    d.io.in.bits.memWrite.poke((op == 5).B)
    d.io.in.bits.illegal.poke(false.B)
  }
  private def noEffects(d: EXU): Unit = {
    d.io.out.bits.regWrite.expect(false.B)
    d.io.out.bits.memRead.expect(false.B)
    d.io.out.bits.memWrite.expect(false.B)
    d.io.out.bits.result.expect(0.U)
    d.io.out.bits.memAddr.expect(0.U)
    d.io.out.bits.storeData.expect(0.U)
    d.io.redirectValid.expect(false.B)
    d.io.redirectPC.expect(0.U)
  }

  test("十条指令区分运算结果、访存地址、store 数据与跳转目标") {
    simulate(new EXU) { d =>
      // op,a,b,imm,result,address,store,target；target=-1 表示不重定向。
      val cases = Seq(
        (1,10,3,99,13,0,0,-1), (2,10,3,99,7,0,0,-1),
        (3,10,999,-3,7,0,0,-1), (4,0x2000,999,-4,0,0x1ffc,0,-1),
        (5,0x2000,0x55,-4,0,0x1ffc,0x55,-1),
        (6,7,7,16,0,0,0,0x1010), (7,99,88,0x12345000,0x12345000,0,0,-1),
        (8,99,88,0x2000,0x3000,0,0,-1),
        (9,99,88,-16,0x1004,0,0,0xff0), (10,0x2001,88,4,0x1004,0,0,0x2004)
      )
      for ((op,a,b,imm,result,addr,store,target) <- cases) {
        drive(d,op,a,b,imm)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        d.io.out.bits.pc.expect(0x1000.U)
        d.io.out.bits.inst.expect("h12345678".U)
        d.io.out.bits.rd.expect(5.U)
        d.io.out.bits.result.expect(result.U)
        d.io.out.bits.memAddr.expect(addr.U)
        d.io.out.bits.storeData.expect(store.U)
        d.io.out.bits.illegal.expect(false.B)
        d.io.out.bits.targetMisaligned.expect(false.B)
        d.io.out.bits.regWrite.expect(Set(1,2,3,4,7,8,9,10).contains(op).B)
        d.io.out.bits.memRead.expect((op == 4).B)
        d.io.out.bits.memWrite.expect((op == 5).B)
        d.io.redirectValid.expect((target >= 0).B)
        d.io.redirectPC.expect((if (target >= 0) target else 0).U)
      }
    }
  }

  test("加减遵循 32 位回绕，固定种子随机输入与软件整数模型一致") {
    simulate(new EXU) { d =>
      val random = new scala.util.Random(20260920L)
      val pairs = Seq((mask,BigInt(1)),(BigInt(0),BigInt(1)),(BigInt("7fffffff",16),BigInt(1))) ++
        Seq.fill(64)((BigInt(32,random),BigInt(32,random)))
      for ((a,b) <- pairs; op <- Seq(1,2,3)) {
        drive(d,op,a,b,imm=b)
        val expected = if (op == 2) a-b else a+b
        d.io.out.bits.result.expect(word(expected).U)
        d.io.out.bits.illegal.expect(false.B)
      }
    }
  }

  test("AUIPC、JAL 链接和跳转目标在 32 位边界回绕") {
    simulate(new EXU) { d =>
      drive(d,8,imm=0x1000,pc=BigInt("fffff000",16))
      d.io.out.bits.result.expect(0.U)
      drive(d,9,imm=8,pc=BigInt("fffffffc",16))
      d.io.out.bits.result.expect(0.U)
      d.io.redirectPC.expect(4.U)
      d.io.redirectValid.expect(true.B)
      drive(d,10,a=mask,imm=5,pc=BigInt("fffffffc",16))
      d.io.out.bits.result.expect(0.U)
      d.io.redirectPC.expect(4.U)
    }
  }

  test("LW 地址不是加载数据，SW 使用独立的 rs2 存储数据，地址不擅自对齐") {
    simulate(new EXU) { d =>
      drive(d,4,a=0,imm= -1)
      d.io.out.bits.memAddr.expect(mask.U)
      d.io.out.bits.result.expect(0.U)
      d.io.out.bits.memRead.expect(true.B)
      d.io.out.bits.targetMisaligned.expect(false.B)
      drive(d,5,a=mask,b=BigInt("deadbeef",16),imm=2)
      d.io.out.bits.memAddr.expect(1.U)
      d.io.out.bits.storeData.expect("hdeadbeef".U)
      d.io.out.bits.result.expect(0.U)
      d.io.out.bits.memWrite.expect(true.B)
    }
  }

  test("BEQ 未成立时即使候选目标未对齐也不产生异常或重定向") {
    simulate(new EXU) { d =>
      drive(d,6,a=1,b=2,imm=2)
      d.io.out.bits.targetMisaligned.expect(false.B)
      d.io.out.bits.illegal.expect(false.B)
      d.io.out.valid.expect(true.B)
      noEffects(d)
    }
  }

  test("JALR 只清除目标 bit0，不能错误地清除 bit1") {
    simulate(new EXU) { d =>
      drive(d,10,a=0x2001)
      d.io.redirectPC.expect(0x2000.U)
      d.io.redirectValid.expect(true.B)
      drive(d,10,a=0x2003)
      d.io.out.bits.targetMisaligned.expect(true.B)
      d.io.out.bits.illegal.expect(false.B)
      d.io.out.valid.expect(true.B)
      noEffects(d)
    }
  }

  test("真正跳转到非四字节边界时交付异常包，禁止写回和重定向") {
    simulate(new EXU) { d =>
      for (op <- Seq(6,9,10)) {
        drive(d,op,a=0x1000,b=0x1000,imm=2)
        d.io.out.bits.targetMisaligned.expect(true.B)
        d.io.out.bits.illegal.expect(false.B)
        d.io.out.bits.pc.expect(0x1000.U)
        d.io.out.bits.rd.expect(5.U)
        d.io.out.valid.expect(true.B)
        noEffects(d)
      }
    }
  }

  test("rd 为零不写寄存器，但 JAL 跳转与 LW 访存继续执行") {
    simulate(new EXU) { d =>
      drive(d,9,imm=16,rd=0)
      d.io.in.bits.regWrite.poke(true.B) // EXU 仍需守住 x0。
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.result.expect(0x1004.U)
      d.io.redirectValid.expect(true.B)
      drive(d,4,a=0x2000,rd=0)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.memRead.expect(true.B)
    }
  }

  test("上游非法标记和未知 op 均交付非法包，并屏蔽错误控制") {
    simulate(new EXU) { d =>
      for (op <- Seq(0,11,15,5,9)) {
        drive(d,op,a=3,b=7,imm=2)
        d.io.in.bits.illegal.poke((op == 5 || op == 9).B)
        d.io.in.bits.regWrite.poke(true.B)
        d.io.in.bits.memRead.poke(true.B)
        d.io.in.bits.memWrite.poke(true.B)
        d.io.out.bits.illegal.expect(true.B)
        d.io.out.bits.targetMisaligned.expect(false.B)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.inst.expect("h12345678".U)
        noEffects(d)
      }
    }
  }

  test("操作能力与输入控制共同决定写回和访存，不凭 op 强行打开控制") {
    simulate(new EXU) { d =>
      drive(d,1,a=7,b=8)
      d.io.in.bits.regWrite.poke(false.B)
      d.io.in.bits.memRead.poke(true.B)
      d.io.in.bits.memWrite.poke(true.B)
      d.io.out.bits.result.expect(15.U)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.memRead.expect(false.B)
      d.io.out.bits.memWrite.expect(false.B)
      drive(d,4,a=0x2000)
      d.io.in.bits.memRead.poke(false.B)
      d.io.out.bits.memRead.expect(false.B)
      drive(d,5,a=0x2000,b=7)
      d.io.in.bits.memWrite.poke(false.B)
      d.io.in.bits.regWrite.poke(true.B)
      d.io.out.bits.memWrite.expect(false.B)
      d.io.out.bits.regWrite.expect(false.B)
    }
  }

  test("下游暂停时保持有效结果，跳转等待真正交付才发出") {
    simulate(new EXU) { d =>
      drive(d,9,imm=16)
      d.io.out.ready.poke(false.B)
      for (_ <- 0 until 3) {
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(false.B)
        d.io.out.bits.result.expect(0x1004.U)
        d.io.redirectValid.expect(false.B)
        d.io.redirectPC.expect(0.U)
        d.clock.step()
      }
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(true.B)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x1010.U)
      d.clock.step()
      d.io.in.valid.poke(false.B) // 上游在交付后撤销，不能要求 EXU 猜测是否同一条指令。
      d.io.out.valid.expect(false.B)
      d.io.redirectValid.expect(false.B)
    }
  }

  test("连续两条有效跳转可以连续重定向，不用全局已跳转标记吞掉第二条") {
    simulate(new EXU) { d =>
      drive(d,9,imm=16)
      d.io.redirectPC.expect(0x1010.U)
      d.clock.step()
      drive(d,10,a=0x3000,pc=0x2000)
      d.io.redirectValid.expect(true.B)
      d.io.redirectPC.expect(0x3000.U)
      d.io.out.bits.result.expect(0x2004.U)
    }
  }

  test("无有效输入、flush、reset 均不产生重定向，flush/reset 禁止双向交付") {
    simulate(new EXU) { d =>
      drive(d,9,imm=16)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      d.io.redirectValid.expect(false.B)
      d.io.in.valid.poke(true.B)
      d.io.flush.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.reset.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.io.redirectValid.expect(false.B)
      d.clock.step()
      d.reset.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.redirectValid.expect(true.B)
    }
  }

  test("连续 SW、JAL、ADD 不残留地址、存储数据和跳转控制") {
    simulate(new EXU) { d =>
      drive(d,5,a=0x2000,b=9)
      d.io.out.bits.memWrite.expect(true.B)
      drive(d,9,imm=16)
      d.io.out.bits.memWrite.expect(false.B)
      d.io.out.bits.memAddr.expect(0.U)
      d.io.out.bits.storeData.expect(0.U)
      d.io.redirectValid.expect(true.B)
      drive(d,1,a=2,b=3)
      d.io.out.bits.result.expect(5.U)
      d.io.redirectValid.expect(false.B)
      d.io.redirectPC.expect(0.U)
      d.io.out.bits.targetMisaligned.expect(false.B)
    }
  }
}
