# 目标：BEQ 条件不成立时，顺序路径上的 SW 必须执行一次。
# 入口 0x80000000，每条指令占 4 字节。
    lui  x1, 0x1        # x1 = 0x1000，数据 RAM 基址
    addi x2, x0, 19
    beq  x2, x0, readback   # 19 != 0，继续执行 SW
    sw   x2, 4(x1)
readback:
    lw   x3, 4(x1)
# 验收：五条指令依次提交，RAM 在 0x1004 接受一次写、一次读，最后 x3=19。
