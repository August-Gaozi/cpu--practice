`timescale 1ns/1ps

module tb_sr;
  reg s, r;
  wire q, qb;
  NorSR dut(.s(s), .r(r), .q(q), .qb(qb));

  task check(input bit expected);
    #10;
    if ({q, qb} !== {expected, ~expected})
      $fatal(1, "SR: s=%b r=%b q=%b qb=%b, expected q=%b qb=%b",
             s, r, q, qb, expected, ~expected);
  endtask

  initial begin
    s = 1; r = 0; check(1);
    s = 0;        check(1);  // 两个输入均为零，保留之前的 1。
    r = 1;        check(0);
    r = 0;        check(0);  // 同一组输入，此时保留之前的 0。
    $display("PASS tb_sr");
    $finish;
  end
endmodule

module tb_latch;
  reg d, en;
  wire q;
  GateDLatch dut(.d(d), .en(en), .q(q));

  task check(input bit expected);
    #10;
    if (q !== expected)
      $fatal(1, "D latch: en=%b d=%b q=%b, expected %b", en, d, q, expected);
  endtask

  initial begin
    en = 1; d = 0; check(0);
    d = 1;         check(1);  // en 持续为 1，d 改变后 q 也跟随。
    en = 0;        check(1);
    d = 0;         check(1);  // 关上后改变 d，q 仍保持。
    en = 1;        check(0);
    en = 0;        check(0);
    d = 1;         check(0);
    en = 1;        check(1);
    $display("PASS tb_latch");
    $finish;
  end
endmodule

module tb_dff;
  reg clock, reset, d, wen;
  wire q;
  GateDFF dut(.clock(clock), .reset(reset), .io_d(d), .io_wen(wen), .io_q(q));

  task check(input bit expected);
    #10;
    if (q !== expected)
      $fatal(1, "DFF: clock=%b reset=%b wen=%b d=%b q=%b, expected %b",
             clock, reset, wen, d, q, expected);
  endtask

  initial begin
    clock = 0; reset = 1; wen = 1; d = 1;
    #10; clock = 1; check(0);  // 首个复位沿建立已知状态。
    reset = 0;      check(0);
    clock = 0;      check(0);  // 低电平时即使 d=1，q 也尚未更新。
    clock = 1;      check(1);
    d = 0;          check(1);  // 高电平期间改变 d，q 保持。
    clock = 0;      check(1);
    clock = 1;      check(0);  // 连续两个上升沿分别写 1 和 0。
    clock = 0;      check(0);
    wen = 0; d = 1; check(0);
    clock = 1;      check(0);  // wen=0，跨过上升沿仍保持。
    clock = 0;      check(0);
    wen = 1;        check(0);
    clock = 1;      check(1);
    wen = 0; d = 0; check(1);
    clock = 0;      check(1);
    clock = 1;      check(1);  // 同样检查禁写时保留 1。
    wen = 1; d = 1; reset = 1; check(1);  // 同步复位在上升沿生效。
    clock = 0;      check(1);
    clock = 1;      check(0);  // reset 优先于同时有效的写 1。
    $display("PASS tb_dff");
    $finish;
  end
endmodule
