//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite

// 两个读口是组合读，带同拍写优先旁路；真正存储只在时钟沿更新。
class RegFileSpec extends AnyFunSuite with ChiselSim {
  // NorSR 的交叉 NOR 反馈保存一位状态。让本套门级仿真接受这个反馈环。
  private implicit val gateSimulator: HasSimulator = HasSimulator.simulators.verilator(
    svsim.CommonCompilationSettings(),
    svsim.verilator.Backend.CompilationSettings.default.withDisabledWarnings(Seq("UNOPTFLAT"))
  )

  private val mask = (BigInt(1) << 32) - 1
  private def word(n: BigInt): BigInt = n & mask

  private def start(d: RegFile): Unit = {
    d.io.rs1Addr.poke(0.U)
    d.io.rs2Addr.poke(0.U)
    d.io.wen.poke(false.B)
    d.io.waddr.poke(0.U)
    d.io.wdata.poke(0.U)
  }

  private def read(d: RegFile, rs1: Int, rs2: Int, first: BigInt, second: BigInt): Unit = {
    d.io.rs1Addr.poke(rs1.U)
    d.io.rs2Addr.poke(rs2.U)
    d.io.rs1Data.expect(word(first).U)
    d.io.rs2Data.expect(word(second).U)
  }

  private def write(d: RegFile, rd: Int, data: BigInt): Unit = {
    d.io.waddr.poke(rd.U)
    d.io.wdata.poke(word(data).U)
    d.io.wen.poke(true.B)
    d.clock.step()
    d.io.wen.poke(false.B)
  }

  test("复位后全部 32 个寄存器为零，两个读口可不等时钟独立选择地址") {
    simulate(new RegFile) { d =>
      start(d)
      // ChiselSim 在用户测试体之前完成初始复位。
      for (n <- 0 until 32) {
        read(d, n, 31 - n, 0, 0)
      }
    }
  }

  test("x1 到 x31 可分别写入并长期保持，不发生地址混淆或只保存最后一次写入") {
    simulate(new RegFile) { d =>
      start(d)
      def expected(n: Int): BigInt =
        if (n == 0) BigInt(0) else BigInt("80000000", 16) + BigInt(n) * 0x10203
      for (n <- 1 until 32) write(d, n, expected(n))
      d.clock.step(3)
      for (n <- 0 until 32) {
        read(d, n, 31 - n, expected(n), expected(31 - n))
      }
      write(d, 16, BigInt("ffffffff", 16))
      read(d, 16, 15, BigInt("ffffffff", 16), expected(15))
      read(d, 17, 31, expected(17), expected(31))
    }
  }

  test("x0 始终返回零，写 x0 不产生旁路也不改变任何已存数据") {
    simulate(new RegFile) { d =>
      start(d)
      write(d, 5, 55)
      d.io.waddr.poke(0.U)
      d.io.wdata.poke("hffffffff".U)
      d.io.wen.poke(true.B)
      read(d, 0, 0, 0, 0)
      read(d, 0, 5, 0, 55)
      read(d, 5, 0, 55, 0)
      d.clock.step(2)
      d.io.wen.poke(false.B)
      read(d, 0, 0, 0, 0)
      read(d, 5, 0, 55, 0)
      d.io.waddr.poke(5.U)
      d.io.wdata.poke(99.U)
      d.io.wen.poke(true.B)
      read(d, 0, 0, 0, 0) // 写普通寄存器时，两个 x0 读口仍不能被旁路污染。
      d.clock.step()
      d.io.wen.poke(false.B)
      read(d, 0, 5, 0, 99)
    }
  }

  test("wen 为假时忽略写地址和写数据，既不改存储也不触发旁路") {
    simulate(new RegFile) { d =>
      start(d)
      write(d, 7, 17)
      d.io.waddr.poke(7.U)
      d.io.wdata.poke(123.U)
      read(d, 7, 7, 17, 17)
      d.clock.step(3)
      read(d, 7, 7, 17, 17)
      d.io.waddr.poke(8.U)
      d.io.wdata.poke("hdeadbeef".U)
      read(d, 8, 7, 0, 17)
      d.clock.step()
      read(d, 7, 8, 17, 0)
    }
  }

  test("两个读口同时命中写地址时沿前立即旁路新值，沿后保存该值") {
    simulate(new RegFile) { d =>
      start(d)
      write(d, 3, 2)
      read(d, 3, 3, 2, 2)
      d.io.waddr.poke(3.U)
      d.io.wdata.poke(9.U)
      // 先保持 wen=false：改变 wdata 本身不应改变读取结果。
      read(d, 3, 3, 2, 2)
      d.io.wen.poke(true.B)
      read(d, 3, 3, 9, 9) // 尚未调用 clock.step，组合旁路已经提供 9。
      d.clock.step()
      d.io.wen.poke(false.B)
      d.io.wdata.poke(999.U)
      read(d, 3, 3, 9, 9) // 关闭旁路后，从寄存器存储中读到的仍然是 9。
    }
  }

  test("旁路只影响编号匹配的读口，另一路读取原存储且地址切换不需要时钟") {
    simulate(new RegFile) { d =>
      start(d)
      write(d, 3, 30)
      write(d, 4, 40)
      read(d, 3, 4, 30, 40)
      d.io.waddr.poke(3.U)
      d.io.wdata.poke(99.U)
      d.io.wen.poke(true.B)
      read(d, 3, 4, 99, 40)
      read(d, 4, 3, 40, 99)
      read(d, 6, 4, 0, 40)
      read(d, 3, 3, 99, 99)
      d.clock.step()
      d.io.wen.poke(false.B)
      read(d, 3, 4, 99, 40)
    }
  }

  test("复位当拍读口强制归零并优先于写入和旁路，采样后清除全部架构状态") {
    simulate(new RegFile) { d =>
      start(d)
      for (n <- 1 until 32) write(d, n, n + 100)
      d.io.waddr.poke(17.U)
      d.io.wdata.poke("hcafebabe".U)
      d.io.wen.poke(true.B)
      read(d, 17, 1, BigInt("cafebabe", 16), 101)
      d.reset.poke(true.B)
      read(d, 17, 1, 0, 0) // 复位优先，当拍不暴露旧值或待写入的值。
      read(d, 31, 17, 0, 0)
      d.clock.step()
      d.io.waddr.poke(31.U)
      d.io.wdata.poke("hffffffff".U)
      read(d, 31, 31, 0, 0)
      d.clock.step()
      d.io.wen.poke(false.B)
      d.reset.poke(false.B)
      for (n <- 0 until 32) read(d, n, 31 - n, 0, 0)
      write(d, 9, 1234)
      read(d, 9, 17, 1234, 0)
    }
  }

  test("固定种子随机连续读写与软件寄存器模型一致，分别检查沿前旁路和沿后保存") {
    simulate(new RegFile) { d =>
      start(d)
      val random = new scala.util.Random(20261020L)
      val registers = Array.fill(32)(BigInt(0))
      for (cycle <- 0 until 128) {
        val rd = if (cycle % 11 == 0) 0 else random.nextInt(32)
        val rs1 = if (cycle % 3 == 0) rd else random.nextInt(32)
        val rs2 = if (cycle % 4 == 0) rd else random.nextInt(32)
        val data = BigInt(32, random)
        val enable = random.nextInt(4) != 0
        d.io.wen.poke(false.B)
        d.io.waddr.poke(rd.U)
        d.io.wdata.poke(data.U)
        read(d, rs1, rs2, registers(rs1), registers(rs2))
        d.io.wen.poke(enable.B)
        def expected(rs: Int): BigInt =
          if (rs == 0) BigInt(0)
          else if (enable && rd != 0 && rd == rs) data
          else registers(rs)
        read(d, rs1, rs2, expected(rs1), expected(rs2))
        d.clock.step()
        if (enable && rd != 0) registers(rd) = data
        d.io.wen.poke(false.B)
        read(d, rs1, rs2, registers(rs1), registers(rs2))
      }
      for (n <- 0 until 32) read(d, n, 31 - n, registers(n), registers(31 - n))
    }
  }
}
