//> using test.dep org.scalatest::scalatest:3.2.19

import chisel3._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funsuite.AnyFunSuite
import scala.collection.mutable.ArrayBuffer

class CPUFaultSpec extends AnyFunSuite with ChiselSim {
  private implicit val gateSimulator: HasSimulator = HasSimulator.simulators.verilator(
    svsim.CommonCompilationSettings(),
    svsim.verilator.Backend.CompilationSettings.default.withDisabledWarnings(Seq("UNOPTFLAT"))
  )
  private val entry = BigInt("80000000", 16)

  private def fetch(cpu: CPU, words: Seq[Int]): Unit = {
    val offset = cpu.io.imemAddr.peek().litValue - entry
    val inst = if (offset >= 0 && offset % 4 == 0 && offset < words.size * 4)
      Some(words((offset / 4).toInt)) else None
    cpu.io.imemValid.poke(inst.isDefined.B)
    cpu.io.imemInst.poke(inst.getOrElse(0).U)
  }

  test("已有未返回 LW 时共同复位 CPU 与内存接口，入口重新执行且没有旧响应") {
    simulate(new CPU) { cpu =>
      val io = cpu.io
      io.commit.ready.poke(true.B)
      io.dmemReq.ready.poke(true.B)
      io.dmemResp.valid.poke(false.B)
      io.dmemResp.bits.rdata.poke(0.U)
      io.dmemResp.bits.error.poke(false.B)

      val beforeReset = Seq(0x000010b7, 0x0000a203) // lui x1,1; lw x4,0(x1)
      var oldRequests = 0
      var oldCommits = 0
      for (_ <- 0 until 32) {
        fetch(cpu, beforeReset)
        if (io.dmemReq.valid.peek().litToBoolean) {
          io.dmemReq.bits.addr.expect(0x1000.U)
          io.dmemReq.bits.write.expect(false.B)
          oldRequests += 1
        }
        if (io.commit.valid.peek().litToBoolean) {
          io.commit.bits.pc.expect(entry.U)
          io.commit.bits.regWrite.expect(true.B)
          io.commit.bits.rd.expect(1.U)
          io.commit.bits.wdata.expect(0x1000.U)
          oldCommits += 1
        }
        cpu.clock.step()
      }
      assert(oldRequests == 1 && oldCommits == 1)
      io.dmemResp.ready.expect(true.B)
      cpu.reset.poke(true.B)
      io.commit.valid.expect(false.B)
      io.dmemReq.valid.expect(false.B)
      io.dmemResp.ready.expect(false.B)
      cpu.clock.step(2)
      // 内存侧也已丢弃复位前的未完成事务，以后只对新请求给出响应。
      cpu.reset.poke(false.B)
      io.imemAddr.expect(entry.U)

      // 上一轮的 x1=0x1000 已清零，第一条应写 x5=1。随后读实际 RAM 窗口内的新地址。
      val program = Seq(0x00108293, 0x000010b7, 0x0040a203) // addi x5,x1,1; lui x1,1; lw x4,4(x1)
      val expected = Seq((5, 1), (1, 0x1000), (4, 37))
      var due = Option.empty[Int]
      var committed = 0
      for (cycle <- 0 until 45) {
        fetch(cpu, program)
        io.dmemResp.valid.poke(due.contains(cycle).B)
        io.dmemResp.bits.rdata.poke(37.U)
        if (io.dmemReq.valid.peek().litToBoolean) {
          assert(due.isEmpty)
          io.dmemReq.bits.addr.expect(0x1004.U)
          io.dmemReq.bits.write.expect(false.B)
          due = Some(cycle + 3)
        }
        if (due.contains(cycle)) io.dmemResp.ready.expect(true.B)
        if (io.commit.valid.peek().litToBoolean) {
          assert(committed < expected.size)
          io.commit.bits.pc.expect((entry + committed * 4).U)
          io.commit.bits.inst.expect(program(committed).U)
          io.commit.bits.regWrite.expect(true.B)
          io.commit.bits.rd.expect(expected(committed)._1.U)
          io.commit.bits.wdata.expect(expected(committed)._2.U)
          committed += 1
        }
        cpu.clock.step()
      }
      assert(committed == expected.size && due.isDefined)
    }
  }

  private def checkFault(cpu: CPU, inst: Int, flag: String, withYounger: Boolean): Unit = {
    val io = cpu.io
    val prefix = Seq(0x000010b7, 0x01300113, inst)
    // 年轻指令是向合法 RAM 地址写 19 的 SW，以及写 x3 的 ADDI。
    val program = if (withYounger) prefix ++ Seq(0x0020a223, 0x01700193) else prefix
    io.commit.ready.poke(true.B)
    io.dmemReq.ready.poke(true.B)
    val commitPCs = ArrayBuffer.empty[BigInt]
    val trace = ArrayBuffer.empty[String]
    val writes = ArrayBuffer.empty[Int]
    var response = Option.empty[(Int, Boolean)]
    var readCount = 0
    var held = 0
    for (cycle <- 0 until 70) {
      fetch(cpu, program)
      val returning = response.filter(_._1 == cycle)
      io.dmemResp.valid.poke(returning.isDefined.B)
      io.dmemResp.bits.rdata.poke(0.U)
      io.dmemResp.bits.error.poke(returning.exists(_._2).B)

      val faultOffered = io.commit.valid.peek().litToBoolean &&
        io.commit.bits.pc.peek().litValue == entry + 8
      val stall = faultOffered && held < 6
      io.commit.ready.poke((!stall).B)
      if (stall) held += 1
      if (returning.isDefined) {
        io.dmemResp.ready.expect(true.B)
        response = None
      }
      if (io.dmemReq.valid.peek().litToBoolean) {
        assert(response.isEmpty, "同一时间出现两笔访存")
        if (io.dmemReq.bits.write.peek().litToBoolean) {
          io.dmemReq.bits.addr.expect(0x1004.U)
          io.dmemReq.bits.wdata.expect(19.U)
          writes += cycle
          response = Some((cycle + 1, false))
        } else {
          io.dmemReq.bits.addr.expect(0x1000.U)
          readCount += 1
          response = Some((cycle + 4, true))
        }
      }
      if (io.commit.valid.peek().litToBoolean) {
        val c = io.commit.bits
        val pc = c.pc.peek().litValue
        if (faultOffered) {
          c.inst.expect(inst.U)
          c.regWrite.expect(false.B)
          c.illegal.expect((flag == "illegal").B)
          c.targetMisaligned.expect((flag == "targetMisaligned").B)
          c.addrMisaligned.expect((flag == "addrMisaligned").B)
          c.accessFault.expect((flag == "accessFault").B)
        } else if (pc == entry || pc == entry + 4) {
          c.regWrite.expect(true.B)
          c.rd.expect((if (pc == entry) 1 else 2).U)
          c.wdata.expect((if (pc == entry) 0x1000 else 19).U)
        }
        if (!stall) {
          commitPCs += pc
          val write = if (c.regWrite.peek().litToBoolean)
            s" x${c.rd.peek().litValue}=${c.wdata.peek().litValue}" else ""
          trace += s"C$cycle:0x${pc.toString(16)}$write"
        }
      }
      cpu.clock.step()
    }
    assert(held == 6)
    assert(readCount == (if (flag == "accessFault") 1 else 0))
    withClue(s"提交 ${trace.mkString(", ")}；0x1004 的写请求握手拍 ${writes.mkString(", ")}。") {
      assert(writes.isEmpty, "故障后出现年轻 SW")
      assert(commitPCs.toList == List(entry, entry + 4, entry + 8))
    }
  }

  private val faults = Seq(
    (0x00000000, "illegal"),           // 非法指令
    (0x0020a203, "addrMisaligned"),    // lw x4,2(x1)
    (0x0020026f, "targetMisaligned"),  // jal x4,+2
    (0x0000a203, "accessFault")        // lw x4,0(x1)，四拍后返回错误
  )
  test("故障报告：四种故障均保留两条老指令的写回，提交暂停后恰好交付一次故障") {
    simulate(new CPU) { cpu =>
      for ((inst, flag) <- faults) {
        cpu.reset.poke(true.B)
        cpu.clock.step(2)
        cpu.reset.poke(false.B)
        withClue(flag) { checkFault(cpu, inst, flag, withYounger = false) }
      }
    }
  }

  for ((inst, flag) <- faults) {
    test(s"故障停止：$flag 即使提交暂停也要拦下年轻 SW 和寄存器写回") {
      simulate(new CPU) { cpu => checkFault(cpu, inst, flag, withYounger = true) }
    }
  }

  test("故障交付后持续提供有效指令，取指 PC 保持到复位，随后从入口重新执行") {
    simulate(new CPU) { cpu =>
      checkFault(cpu, 0, "illegal", withYounger = true)
      val io = cpu.io
      val stoppedPC = io.imemAddr.peek().litValue
      // 每个取指地址都提供 SW，避免有限长 ROM 到头后 imemValid=0 掩盖前端误重启。
      io.imemValid.poke(true.B)
      io.imemInst.poke(0x0020a223.U) // sw x2,4(x1)
      for (_ <- 0 until 16) {
        io.imemAddr.expect(stoppedPC.U)
        io.dmemReq.valid.expect(false.B)
        io.commit.valid.expect(false.B)
        cpu.clock.step()
      }
      io.imemAddr.expect(stoppedPC.U)

      cpu.reset.poke(true.B)
      cpu.clock.step()
      cpu.reset.poke(false.B)
      io.imemAddr.expect(entry.U)
      val restart = Seq(0x00708293) // addi x5,x1,7，复位后的 x1 为 0
      var commits = 0
      for (_ <- 0 until 20) {
        fetch(cpu, restart)
        io.dmemReq.valid.expect(false.B)
        if (io.commit.valid.peek().litToBoolean) {
          io.commit.bits.pc.expect(entry.U)
          io.commit.bits.inst.expect(restart.head.U)
          io.commit.bits.regWrite.expect(true.B)
          io.commit.bits.rd.expect(5.U)
          io.commit.bits.wdata.expect(7.U)
          commits += 1
        }
        cpu.clock.step()
      }
      assert(commits == 1)
    }
  }
}
