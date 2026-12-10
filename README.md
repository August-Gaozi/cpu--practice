# cpu-practice

使用 Chisel 学习实现 RV32I 五级单发射 CPU，按 IFU、IDU、EXU、MEM、WB 逐步练习。
当前五级流水线已接通，支持 ADD、SUB、ADDI、LW、SW、BEQ、LUI、AUIPC、JAL 和 JALR。
`SimTop` 连接 CPU、组合取指 ROM 和四字数据 RAM。寄存器堆由门级 D 触发器构成。基础版本支持相关暂停、WB 到 ID 的旁路、分支重定向及故障停机。[整机验证结果](exercises/五级流水线整机验证结果.md)

## IFU 已实现的功能

- 32 位 PC，默认入口 `0x80000000`，每次成功交付指令后前进 4 字节。
- 通过 `Decoupled[FetchPacket]` 向下游发送 PC 和指令；下游暂停时保持 PC。
- 重定向优先于顺序取指，并屏蔽当拍旧指令。
- `halt` 暂停取指，`step` 请求交付一条指令；等待 ROM 或下游时保留请求。
- 重定向、复位或解除暂停时清除待处理的单步请求。

取指接口使用**组合读 ROM**：`imemInst` 必须对应当前 `imemAddr`，
`imemValid` 表示当前地址的数据有效。这不是带请求/响应队列的总线接口。
这里的单步是 IFU 交付一条指令，不表示整颗 CPU 已执行完成一条指令。
IF/ID 通过级间寄存器向译码级传递取指包，冒险单元和顶层控制取指暂停及冲刷。同步 RAM 接口列入后续练习。

## 在本机运行测试

进入项目根目录后执行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test SimTop.scala tests-cpu --server=false --resource-dir exercises/dff/rtl --test-framework org.scalatest.tools.Framework

# 单独复测 IFU
scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
```

整机及配套回归 19 项全部通过。单独的 IFU 测试有 18 项，含 6 项基础取指测试和 12 项暂停/单步测试。
测试代码见 [tests](tests)，覆盖等待、重定向、单步请求合并、模式切换、复位和 PC 回绕。

上面的 `env.sh` 是本机工具环境文件，不包含在仓库中。换一台电脑时需要自行安装
JDK 17、Scala CLI 和 Verilator，并保证它们在 PATH 中。Scala CLI 会根据源码顶部的
配置获取 Scala 2.13.18、Chisel 7.15.0 及编译插件，首次运行需要联网。
本机已验证 Scala CLI 1.16.0、firtool 1.158.0 和 Verilator 5.053；firtool 由 Chisel 工具链获取。
Scala CLI 关于旧版测试运行器及 ScalaTest 可升级的提示，不代表测试失败。

## 生成 SystemVerilog

```sh
scala-cli run IFU.scala --server=false --main-class GenerateIFU
verilator --lint-only --top-module IFU generated/ifu/IFU.sv
```

生成文件、仿真构建目录和工具缓存不纳入 Git；需要时使用以上命令重新生成。

## 学习记录

- [IFU 练习与参考答案](exercises/IFU练习.md)
- [IFU 验证结果与修正记录](exercises/IFU验证结果.md)
- [MEM 练习、参考答案与快响应进阶题](exercises/MEM练习.md)
- [MEM 验证结果与修正记录](exercises/MEM验证结果.md)
- [WB 练习、参考答案与 RegFile 进阶题](exercises/WB练习.md)
- [WB 验证结果与修正记录](exercises/WB验证结果.md)
- [五级流水线集成路线](exercises/五级流水线集成路线.md)
- [CPU 发展路线与下一步练习](exercises/CPU发展路线.md)

本地学习材料另含 RegFile 前的 20 题流水线综合测验、个人答题纸和答案验证记录，位于 `exercises/`。

`IFU.scala` 保留 E01～E10 的题号，便于对照练习说明阅读已完成的实现。
