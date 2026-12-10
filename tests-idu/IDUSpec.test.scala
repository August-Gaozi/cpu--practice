//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// scala-cli test IDU.scala tests-idu --server=false --test-framework org.scalatest.tools.Framework
// 与 IFU 测试分目录，避免尚未完成的 IDU 影响 IFU 的独立测试。
class IDUSpec extends AnyFunSuite with ChiselSim {
  private val pc = BigInt("80000100", 16)
  private val data1 = BigInt("13579bdf", 16)
  private val data2 = BigInt("2468ace0", 16)
  private val mask = (BigInt(1) << 32) - 1

  private def defaults(d: IDU): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.in.bits.pc.poke(pc.U)
    d.io.in.bits.inst.poke(0x13.U)
    d.io.out.ready.poke(true.B)
    d.io.flush.poke(false.B)
    d.io.rs1Data.poke(data1.U)
    d.io.rs2Data.poke(data2.U)
    // 基础回归不启用 WB 旁路；新增输入必须显式初始化。
    d.io.wbValid.poke(false.B)
    d.io.wbRd.poke(0.U)
    d.io.wbData.poke(0.U)
  }

  // 软件编码器从语义参数构造测试指令；检查时仍与原始有符号立即数比较。
  private def encI(imm: Int, opcode: Int = 0x13, funct3: Int = 0, rd: Int = 5, rs1: Int = 1): BigInt =
    (BigInt(imm & 0xfff) << 20) | (BigInt(rs1) << 15) | (BigInt(funct3) << 12) | (BigInt(rd) << 7) | opcode
  private def encS(imm: Int): BigInt = {
    val n = imm & 0xfff
    (BigInt(n >> 5) << 25) | (BigInt(2) << 20) | (BigInt(1) << 15) | (BigInt(2) << 12) | (BigInt(n & 31) << 7) | 0x23
  }
  private def encB(imm: Int): BigInt = {
    val n = imm & 0x1fff
    (BigInt((n >> 12) & 1) << 31) | (BigInt((n >> 5) & 63) << 25) |
      (BigInt(2) << 20) | (BigInt(1) << 15) | (BigInt((n >> 1) & 15) << 8) |
      (BigInt((n >> 11) & 1) << 7) | 0x63
  }
  private def encJ(imm: Int): BigInt = {
    val n = imm & 0x1fffff
    (BigInt((n >> 20) & 1) << 31) | (BigInt((n >> 1) & 1023) << 21) |
      (BigInt((n >> 11) & 1) << 20) | (BigInt((n >> 12) & 255) << 12) | (BigInt(5) << 7) | 0x6f
  }

  test("10 条指令的操作编号、字段、立即数和控制信号正确") {
    simulate(new IDU()) { d =>
      defaults(d)
      // 固定机器码作为独立的基础样例，不使用软件编码器。
      val cases = Seq(
        ("002082b3", 1, BigInt(0), true, true, true, false, false),
        ("402082b3", 2, BigInt(0), true, true, true, false, false),
        ("fff08293", 3, BigInt(-1), true, false, true, false, false),
        ("ffc0a283", 4, BigInt(-4), true, false, true, true, false),
        ("fe20ae23", 5, BigInt(-4), true, true, false, false, true),
        ("fe208ee3", 6, BigInt(-4), true, true, false, false, false),
        ("abcde2b7", 7, BigInt("abcde000", 16), false, false, true, false, false),
        ("80000297", 8, BigInt("80000000", 16), false, false, true, false, false),
        ("ffdff2ef", 9, BigInt(-4), false, false, true, false, false),
        ("ffc082e7", 10, BigInt(-4), true, false, true, false, false)
      )
      for ((hex, op, imm, use1, use2, write, load, store) <- cases) {
        val word = BigInt(hex, 16)
        val rs1 = (word >> 15) & 31
        val rs2 = (word >> 20) & 31
        d.io.in.bits.inst.poke(word.U)
        d.io.out.valid.expect(true.B)
        d.io.out.bits.pc.expect(pc.U)
        d.io.out.bits.inst.expect(word.U)
        d.io.out.bits.rs1.expect(rs1.U)
        d.io.out.bits.rs2.expect(rs2.U)
        d.io.out.bits.rd.expect(((word >> 7) & 31).U)
        d.io.rs1Addr.expect(rs1.U)
        d.io.rs2Addr.expect(rs2.U)
        d.io.out.bits.op.expect(op.U)
        d.io.out.bits.imm.expect((imm & mask).U)
        d.io.out.bits.usesRs1.expect(use1.B)
        d.io.out.bits.usesRs2.expect(use2.B)
        d.io.out.bits.regWrite.expect(write.B)
        d.io.out.bits.memRead.expect(load.B)
        d.io.out.bits.memWrite.expect(store.B)
        d.io.out.bits.illegal.expect(false.B)
        d.io.out.bits.src1.expect((if (use1 && rs1 != 0) data1 else BigInt(0)).U)
        d.io.out.bits.src2.expect((if (use2 && rs2 != 0) data2 else BigInt(0)).U)
      }
    }
  }

  test("I 型的正负边界适用于 ADDI、LW 和 JALR，立即数高位不影响合法性") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (imm <- Seq(-2048, -1, 0, 1, 2047); (opcode, funct3) <- Seq((0x13, 0), (0x03, 2), (0x67, 0))) {
        d.io.in.bits.inst.poke(encI(imm, opcode, funct3).U)
        d.io.out.bits.imm.expect((BigInt(imm) & mask).U)
        d.io.out.bits.illegal.expect(false.B)
      }
    }
  }

  test("S 型拼接与符号扩展覆盖正负边界") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (imm <- Seq(-2048, -33, -1, 0, 31, 2047)) {
        d.io.in.bits.inst.poke(encS(imm).U)
        d.io.out.bits.imm.expect((BigInt(imm) & mask).U)
        d.io.out.bits.memWrite.expect(true.B)
      }
    }
  }

  test("B 型重排正确，保留两字节粒度的偏移供执行级进一步检查") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (imm <- Seq(-4096, -4, -2, 0, 2, 2048, 4094)) {
        d.io.in.bits.inst.poke(encB(imm).U)
        d.io.out.bits.imm.expect((BigInt(imm) & mask).U)
        d.io.out.bits.op.expect(6.U)
      }
    }
  }

  test("U 型低 12 位补零且保留最高位") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (upper <- Seq(0, 1, 0x7ffff, 0x80000, 0xfffff); opcode <- Seq(0x37, 0x17)) {
        d.io.in.bits.inst.poke(((BigInt(upper) << 12) | (BigInt(5) << 7) | opcode).U)
        d.io.out.bits.imm.expect((BigInt(upper) << 12).U)
        d.io.out.bits.usesRs1.expect(false.B)
        d.io.out.bits.usesRs2.expect(false.B)
      }
    }
  }

  test("J 型重排及符号扩展覆盖正负边界") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (imm <- Seq(-1048576, -4, -2, 0, 2, 2048, 1048574)) {
        d.io.in.bits.inst.poke(encJ(imm).U)
        d.io.out.bits.imm.expect((BigInt(imm) & mask).U)
        d.io.out.bits.op.expect(9.U)
        d.io.out.bits.illegal.expect(false.B)
      }
    }
  }

  test("不支持的编码被标记且无访存写回控制，非法指令仍然交付") {
    simulate(new IDU()) { d =>
      defaults(d)
      for (hex <- Seq("00000000", "ffffffff", "022082b3", "002092b3", "4020e2b3", "00008283", "000092e7", "00000073", "00000001", "00001293")) {
        d.io.in.bits.inst.poke(BigInt(hex, 16).U)
        d.io.out.valid.expect(true.B)
        d.io.in.ready.expect(true.B)
        d.io.out.bits.illegal.expect(true.B)
        d.io.out.bits.op.expect(0.U)
        d.io.out.bits.imm.expect(0.U)
        d.io.out.bits.regWrite.expect(false.B)
        d.io.out.bits.memRead.expect(false.B)
        d.io.out.bits.memWrite.expect(false.B)
        d.io.out.bits.usesRs1.expect(false.B)
        d.io.out.bits.usesRs2.expect(false.B)
        d.io.out.bits.src1.expect(0.U)
        d.io.out.bits.src2.expect(0.U)
      }
    }
  }

  test("x0 读取恒零，写 x0 禁止写回，但 LW x0 仍保留访存") {
    simulate(new IDU()) { d =>
      defaults(d)
      d.io.in.bits.inst.poke(encI(7, rd = 0, rs1 = 0).U)
      d.io.out.bits.src1.expect(0.U)
      d.io.out.bits.src2.expect(0.U)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.illegal.expect(false.B)
      d.io.in.bits.inst.poke(encI(0, 0x03, 2, rd = 0, rs1 = 0).U)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.memRead.expect(true.B)
      d.io.in.bits.inst.poke(0x000002b3.U) // ADD x5,x0,x0
      d.io.out.bits.src1.expect(0.U)
      d.io.out.bits.src2.expect(0.U)
      d.io.out.bits.regWrite.expect(true.B)
    }
  }

  test("无输入时不交付，背压阻止接收，但不抹掉有效解码结果") {
    simulate(new IDU()) { d =>
      defaults(d)
      d.io.in.bits.inst.poke(0x002082b3.U)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      d.io.in.valid.poke(true.B)
      d.io.out.ready.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(false.B)
      d.clock.step(3)
      d.io.out.bits.pc.expect(pc.U)
      d.io.out.bits.op.expect(1.U)
      d.io.out.bits.src1.expect(data1.U)
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(true.B)
    }
  }

  test("flush 和复位均屏蔽接收与交付，解除后组合恢复") {
    simulate(new IDU()) { d =>
      defaults(d)
      d.io.flush.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
      d.reset.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      d.reset.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
    }
  }

  test("连续更换指令不会残留上一条的写内存标记或立即数") {
    simulate(new IDU()) { d =>
      defaults(d)
      d.io.in.bits.inst.poke(encS(-4).U)
      d.io.out.bits.memWrite.expect(true.B)
      d.io.in.bits.inst.poke(0x002082b3.U)
      d.io.out.bits.memWrite.expect(false.B)
      d.io.out.bits.imm.expect(0.U)
      d.io.out.bits.regWrite.expect(true.B)
      d.io.in.bits.inst.poke(0.U)
      d.io.out.bits.regWrite.expect(false.B)
      d.io.out.bits.op.expect(0.U)
      d.io.out.bits.illegal.expect(true.B)
    }
  }
}
