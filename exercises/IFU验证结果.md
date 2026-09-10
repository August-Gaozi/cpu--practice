# IFU 单步取指验证结果

验证日期：2026-09-10。按 `IFU练习.md` 第三阶段的约定验证。

## 最新复测结果

项目中的 `IFU.scala` 已补上正常模式下清除单步请求的逻辑。最新复测 **18 项全部通过**：

| 测试分组 | 总数 | 通过 | 失败 |
|---|---:|---:|---:|
| 基础 IFU | 6 | 6 | 0 |
| 暂停与单步扩展 | 12 | 12 | 0 |
| 合计 | 18 | 18 | 0 |

你的修正是在记录 `step` 后添加 `when(!io.halt) { stepPending := false.B }`。
后面的有效赋值覆盖前面的记录，确保解除暂停后，即使 ROM/下游未就绪也不会残留请求。
随后重定向和实际交付分支仍然优先清除请求，符合练习约定。

当前源码也已成功生成 SystemVerilog，并通过
`verilator --lint-only --top-module IFU generated/ifu/IFU.sv` 检查。

以下保留首次验证的问题及分析，便于回顾；不代表当前代码仍有这些失败。

## 首次验证结果（修正前）

| 测试分组 | 总数 | 通过 | 失败 |
|---|---:|---:|---:|
| 基础 IFU | 6 | 6 | 0 |
| 暂停与单步扩展 | 12 | 8 | 4 |
| 合计 | 18 | 14 | 4 |

已验证通过的行为：暂停保持、同拍单步交付、单步等待 ROM 和下游、请求合并、
交付当拍新请求不额外排队、重定向取消请求、正常模式连续取指、复位优先级。

4 个失败用例对应同一个遗漏：**`halt=false` 时没有无条件清除单步请求。**

| 失败场景 | 应有行为 | 当前行为 |
|---|---|---|
| 解除暂停，但下游不能接收 | 清除旧请求 | 保留旧请求 |
| 解除暂停，但 ROM 数据未就绪 | 清除旧请求 | 保留旧请求 |
| 正常模式中出现 step，但下游不能接收 | 忽略新请求 | 记住新请求 |
| 正常模式中出现 step，但 ROM 数据未就绪 | 忽略新请求 | 记住新请求 |

这些用例在恢复 `halt=true`、没有新 `step` 且 ROM/下游都就绪之后检查输出：
期望 `out.valid=false`，实际为 `true`，意味着若继续到下一时钟沿就会多交付一条指令。

## 当时为什么会发生

修正前的代码在 `step` 有效时设置 `stepPending`，仅在重定向、实际交付或复位时清除。
若正常模式中 ROM/下游未就绪，`out.fire` 不成立，就不会触发交付分支中的清除。
因此旧请求或本应被忽略的新请求，可能被带到下一次暂停。

一个最小复现过程：

| 拍 | halt | step | imemValid | out.ready | 预期 |
|---|---|---|---|---|---|
| 0 | 1 | 1 | 1 | 0 | 记住请求，暂不交付 |
| 1 | 0 | 0 | 1 | 0 | 解除暂停，清除请求，即使本拍无法交付 |
| 2 | 1 | 0 | 1 | 1 | 无请求，应该保持暂停 |

修正前的实现到第 2 拍会输出有效指令。

## 最小修正方案

将原来的请求记录分支：

```scala
when(io.step) {
  stepPending := true.B
}
```

改为：

```scala
when(!io.halt) {
  // 正常运行模式不保留单步请求，包括不能交付的周期。
  stepPending := false.B
}.elsewhen(io.step) {
  stepPending := true.B
}
```

后面的 PC 更新、重定向清除和交付清除分支继续保留。
同一寄存器在多个条件块中被赋值时，后面的有效赋值优先；
因此后面的重定向/交付清除仍然能覆盖前面的请求记录，符合本题约定。

首次验证保留了你的 `IFU.scala`，修正方案在临时副本中单独验证。

临时副本采用上述最小修改后，**18 项测试全部通过**，并成功生成 SystemVerilog、
通过 `verilator --lint-only --top-module IFU generated/ifu/IFU.sv` 检查。
之后你已修正项目源码，最新复测结果见本文开头。
临时副本的日志保存在 `build/verification/ifu-step-candidate.log` 和
`build/verification/ifu-step-candidate-rtl.log`。

## 已增加的测试与复测命令

- `tests/IFUSpec.test.scala`：原基础测试显式初始化 `halt=false`、`step=false`。
- `tests/IFUStepSpec.test.scala`：新增 12 项单步功能测试，检查端口行为，不依赖内部状态名称。

在项目目录运行：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
scala-cli test IFU.scala tests --server=false --test-framework org.scalatest.tools.Framework
```

本轮原始实现的日志在 `build/verification/ifu-step-original.log`。
`build/` 是本地生成目录，已被 Git 忽略。

验证范围是当前约定下的组合读 ROM 和 IFU 交付行为；尚未连接整条 CPU 流水线，
也没有验证同步 RAM、总线响应、精确异常或 FPGA 时序。
