# IDU 与 WB 旁路验证结果

验证日期：2026-10-11。验证对象为你当前完成的 `IDU.scala`，本轮未修改该源码。

## 结果

| 检查 | 结果 |
|---|---|
| 基础译码回归 | 11/11 项通过 |
| WB → ID 旁路实践 | 10/10 项通过 |
| 合计 | 21 项通过，0 项失败 |
| 当前源码生成 SystemVerilog | 通过 |
| Verilator lint | 通过 |

在本练习约定及这些测试范围内，当前实现正确。

## 本轮增加的验证

`tests-idu/IDUSpec.test.scala` 为新增端口显式设置 wbValid=false、wbRd=0、wbData=0，
让原有基础测试独立检查无旁路时的行为。

新增 `tests-idu/IDUBypassSpec.test.scala`，覆盖：

- rs1 单独命中、rs2 单独命中，以及两源同时命中。
- wbValid 无效或编号不匹配时仍选寄存器堆数据；新值为零时仍正确旁路。
- x0、未使用的源、立即数字段巧合匹配及非法指令保护。
- SW 存储数据与基址、BEQ 比较源、LW/JALR 基址旁路。
- 当前指令写 x0 时，仍可旁路它使用的源寄存器。
- 下游等待期间，WB 写回后撤销旁路，由已更新的寄存器堆读值接续。
- WB 命中不绕过输入 valid、flush 和 reset 的交付控制。

测试直接观察公开端口，不依赖内部 hit/read 信号名称。

## 复测命令

在项目根目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test IDU.scala tests-idu --server=false --test-framework org.scalatest.tools.Framework
```

生成与检查当前 RTL：

```sh
scala-cli run IDU.scala --server=false --main-class GenerateIDU
verilator --lint-only --top-module IDU generated/idu/IDU.sv
```

日志在 `build/verification/idu-bypass-tests.log` 和 `build/verification/idu-bypass-rtl.log`，
生成文件在 `generated/idu/IDU.sv`；这些目录被 Git 忽略。
版本升级及测试运行器提示不代表测试失败。

## wbValid 的含义与验证边界

此接口的 wbValid 由 WB/顶层给出，表示本拍有有效寄存器写回。
生成它需要看 WB 流水项有效性、该条指令的 regWrite、rd 非零，以及数据就绪、
未取消且允许本拍写回等条件；不需要知道 IDU 正在读哪个寄存器。

例如 WB 向 x3 写入 9 时，IDU 读 x7 不影响 wbValid 为 true，只会使源匹配失败。
IDU 端的 hit1/hit2 才比较 WB 的目标寄存器编号与当前源寄存器编号。
外层 usesRs1/usesRs2 与 x0 选择再保证未使用源和 x0 始终输出零。

本轮是 IDU 单模块验证：测试直接驱动 WB 端口，并在暂停测试中模拟寄存器堆读值更新。
当前 WB/寄存器堆尚未实现，未验证整条流水线的写回产生、EX/MEM 旁路、load-use 冒险或完整异常提交。
