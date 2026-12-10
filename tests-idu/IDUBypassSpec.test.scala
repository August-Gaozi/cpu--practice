//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 与基础测试一起运行：scala-cli test IDU.scala tests-idu --server=false --test-framework org.scalatest.tools.Framework
// 只检查公开端口，不依赖 hit1/read1 等内部实现名称。
class IDUBypassSpec extends AnyFunSuite with ChiselSim {
  private val old1 = BigInt("13579bdf", 16)
  private val old2 = BigInt("2468ace0", 16)
  private val fresh = BigInt("deadbeef", 16)

  private def init(d: IDU): Unit = {
    d.io.in.valid.poke(true.B)
    d.io.in.bits.pc.poke("h80000100".U)
    d.io.in.bits.inst.poke(0x002082b3.U) // ADD x5,x1,x2
    d.io.out.ready.poke(true.B)
    d.io.flush.poke(false.B)
    d.io.rs1Data.poke(old1.U)
    d.io.rs2Data.poke(old2.U)
    d.io.wbValid.poke(false.B)
    d.io.wbRd.poke(0.U)
    d.io.wbData.poke(fresh.U)
  }

  private def wb(d: IDU, rd: Int, valid: Boolean = true): Unit = {
    d.io.wbValid.poke(valid.B)
    d.io.wbRd.poke(rd.U)
  }

  test("只命中 rs1 或 rs2 时只替换对应源，组合旁路不增加周期") {
    simulate(new IDU) { d =>
      init(d)
      wb(d, 1)
      d.io.out.bits.src1.expect(fresh.U)
      d.io.out.bits.src2.expect(old2.U)
      wb(d, 2)
      d.io.out.bits.src1.expect(old1.U)
      d.io.out.bits.src2.expect(fresh.U)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
      d.io.out.bits.pc.expect("h80000100".U)
      d.io.out.bits.op.expect(1.U)
      d.io.rs1Addr.expect(1.U)
      d.io.rs2Addr.expect(2.U)
    }
  }

  test("两个源同时读取 x3 时均选择同一笔 WB 新数据") {
    simulate(new IDU) { d =>
      init(d)
      d.io.in.bits.inst.poke(0x003182b3.U) // ADD x5,x3,x3
      wb(d, 3)
      d.io.out.bits.src1.expect(fresh.U)
      d.io.out.bits.src2.expect(fresh.U)
      d.io.wbData.poke(0.U) // 新值为零也必须覆盖非零旧值。
      d.io.out.bits.src1.expect(0.U)
      d.io.out.bits.src2.expect(0.U)
    }
  }

  test("编号相同但 WB 无效时不用旁路，WB 有效但不匹配时也不用") {
    simulate(new IDU) { d =>
      init(d)
      for ((rd, valid) <- Seq((1, false), (2, false), (3, true))) {
        wb(d, rd, valid)
        d.io.out.bits.src1.expect(old1.U)
        d.io.out.bits.src2.expect(old2.U)
      }
    }
  }

  test("写 x0 不产生旁路，读取 x0 始终为零") {
    simulate(new IDU) { d =>
      init(d)
      wb(d, 0)
      d.io.out.bits.src1.expect(old1.U)
      d.io.out.bits.src2.expect(old2.U)
      d.io.in.bits.inst.poke(0x000002b3.U) // ADD x5,x0,x0
      d.io.out.bits.src1.expect(0.U)
      d.io.out.bits.src2.expect(0.U)
      d.io.out.bits.regWrite.expect(true.B)
    }
  }

  test("ADDI 的立即数字段碰巧等于 wbRd 时不能给未使用的 rs2 旁路") {
    simulate(new IDU) { d =>
      init(d)
      d.io.in.bits.inst.poke(0x00208293.U) // ADDI x5,x1,2，原始 rs2 位段为 2。
      wb(d, 2)
      d.io.out.bits.src1.expect(old1.U)
      d.io.out.bits.src2.expect(0.U)
      d.io.out.bits.usesRs2.expect(false.B)
      d.io.out.bits.imm.expect(2.U)
      wb(d, 1)
      d.io.out.bits.src1.expect(fresh.U)
      d.io.out.bits.src2.expect(0.U)
    }
  }

  test("LUI、AUIPC、JAL 以及非法指令均不能因原始位段匹配而产生源数据") {
    simulate(new IDU) { d =>
      init(d)
      wb(d, 1)
      // 每个机器码的原始 rs1/rs2 位段都为 1，但均不使用寄存器源。
      for (hex <- Seq("001082b7", "00108297", "001082ef", "021082b3")) {
        d.io.in.bits.inst.poke(BigInt(hex, 16).U)
        d.io.rs1Addr.expect(1.U)
        d.io.rs2Addr.expect(1.U)
        d.io.out.bits.src1.expect(0.U)
        d.io.out.bits.src2.expect(0.U)
        d.io.out.bits.usesRs1.expect(false.B)
        d.io.out.bits.usesRs2.expect(false.B)
        d.io.out.bits.illegal.expect((hex == "021082b3").B) // MUL 不在当前子集中。
        d.io.out.valid.expect(true.B)
      }
    }
  }

  test("SW 的基址与存储数据、BEQ 比较源均支持旁路") {
    simulate(new IDU) { d =>
      init(d)
      for (hex <- Seq("0020a023", "00208063")) { // SW x2,0(x1)；BEQ x1,x2,0
        d.io.in.bits.inst.poke(BigInt(hex, 16).U)
        wb(d, 1)
        d.io.out.bits.src1.expect(fresh.U)
        d.io.out.bits.src2.expect(old2.U)
        wb(d, 2)
        d.io.out.bits.src1.expect(old1.U)
        d.io.out.bits.src2.expect(fresh.U)
        d.io.out.bits.regWrite.expect(false.B)
        d.io.out.bits.memWrite.expect((hex == "0020a023").B)
      }
    }
  }

  test("LW 和 JALR 的基址支持旁路，即使本条指令的 rd 是 x0") {
    simulate(new IDU) { d =>
      init(d)
      wb(d, 1)
      for (hex <- Seq("0000a003", "00008067")) { // LW x0,0(x1)；JALR x0,0(x1)
        d.io.in.bits.inst.poke(BigInt(hex, 16).U)
        d.io.out.bits.src1.expect(fresh.U)
        d.io.out.bits.src2.expect(0.U)
        d.io.out.bits.rd.expect(0.U)
        d.io.out.bits.regWrite.expect(false.B)
        d.io.out.bits.memRead.expect((hex == "0000a003").B)
      }
    }
  }

  test("下游等待时旁路仍有效，WB 完成后从已更新的寄存器堆继续读取") {
    simulate(new IDU) { d =>
      init(d)
      d.io.out.ready.poke(false.B)
      wb(d, 1)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(false.B)
      d.io.out.bits.src1.expect(fresh.U)
      d.clock.step()
      // 模拟 WB 在上一个沿把新值写进寄存器堆；IDU 本身不负责记住 WB。
      d.io.rs1Data.poke(fresh.U)
      wb(d, 1, valid = false)
      d.io.wbData.poke(0.U)
      d.io.out.bits.src1.expect(fresh.U)
      d.clock.step(2)
      d.io.out.ready.poke(true.B)
      d.io.in.ready.expect(true.B)
      d.io.out.bits.src1.expect(fresh.U)
      d.io.out.bits.src2.expect(old2.U)
    }
  }

  test("WB 命中不会绕过 in.valid、flush 或 reset 的传输屏蔽") {
    simulate(new IDU) { d =>
      init(d)
      wb(d, 1)
      d.io.in.valid.poke(false.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(true.B)
      d.io.in.valid.poke(true.B)
      d.io.flush.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      d.io.flush.poke(false.B)
      d.reset.poke(true.B)
      d.io.out.valid.expect(false.B)
      d.io.in.ready.expect(false.B)
      d.clock.step()
      d.reset.poke(false.B)
      d.io.out.valid.expect(true.B)
      d.io.in.ready.expect(true.B)
      d.io.out.bits.src1.expect(fresh.U)
    }
  }
}
