# cpu-practice

使用 Chisel 学习实现 RV32I 五级单发射 CPU，按 IFU、IDU、EXU、MEM、WB 逐步练习。
当前已完成并单独验证 IFU，尚未连接完整流水线。

## IFU 已实现的功能

- 32 位 PC，默认入口 `0x80000000`，每次成功交付指令后前进 4 字节。
- 通过 `Decoupled[FetchPacket]` 向下游发送 PC 和指令；下游暂停时保持 PC。
- 重定向优先于顺序取指，并屏蔽当拍旧指令。
- `halt` 暂停取指，`step` 请求交付一条指令；等待 ROM 或下游时保留请求。
- 重定向、复位或解除暂停时清除待处理的单步请求。

取指接口使用**组合读 ROM**：`imemInst` 必须对应当前 `imemAddr`，
`imemValid` 表示当前地址的数据有效。这不是带请求/响应队列的总线接口。
这里的单步是 IFU 交付一条指令，不表示整颗 CPU 已执行完成一条指令。
IF/ID 寄存器、同步 RAM 接口、异常处理和流水线冒险控制将由后续阶段实现。

## 在本机运行测试

进入项目根目录后执行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
```

共 18 项测试：6 项基础取指测试，12 项暂停/单步测试。当前全部通过。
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

`IFU.scala` 保留 E01～E10 的题号，便于对照练习说明阅读已完成的实现。
