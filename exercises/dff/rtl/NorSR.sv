module NorSR(input wire s, r, output wire q, qb);
  // 练习 1：在这里放两个交叉反馈的 nor 门。原语语法为 nor (输出, 输入1, 输入2)。
  // r=1 应强制 q=0，s=1 应强制 qb=0。每个门的另一个输入来自对面的输出。
  // TODO：写出这两个门实例，再运行 sr 测试。
  nor(q, r, qb);
  nor(qb, s, q);
endmodule
