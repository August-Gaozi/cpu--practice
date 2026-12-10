# 从两个或非门搭出一位 D 触发器

这次从 **NOR 门**开始。你亲手接出保存状态的反馈环，再把它装进 D 锁存器、主从触发器，以后用 32 个这样的单元组成一个字。反馈环的两行门实例写在 SystemVerilog 里，外面的锁存器使能、主从时钟和写使能都由你用 Chisel 接线。这样可以用四态事件仿真直接观察反馈形成的状态。[Chisel 外部模块](https://www.chisel-lang.org/docs/explanations/blackboxes) · [门电路与锁存器图解](https://computationstructures.org/notes/sequential_logic/notes.html)

在项目根目录先加载本机工具：

```sh
source ~/Downloads/cpu-practice-tools/env.sh
```

## 1．两个门为什么能记住 1 位？

打开 [NorSR.sv](rtl/NorSR.sv)，补两个门。一个 NOR 门只有在两个输入都为 0 时才输出 1。写法是 `nor (输出, 输入1, 输入2);`。第一个门输出 Q，R 能把 Q 压成 0；第二个门输出 Q̅，S 能把 Q̅ 压成 0。把每个门的另一个输入接到对面门的输出。代码里用 `qb` 表示 Q̅。

在纸上依次跟踪下表，每行都等电路稳定再进入下一行：

| 操作 | S | R | Q | Q̅ |
|---|---:|---:|---:|---:|
| 置位 | 1 | 0 | 1 | 0 |
| 撤掉置位 | 0 | 0 | 1 | 0 |
| 清零 | 0 | 1 | 0 | 1 |
| 撤掉清零 | 0 | 0 | 0 | 1 |

两次输入都是 `00`，Q 却保留了不同的值。试着指出第二行是哪一根反馈线让 Q 继续为 1。对这种高有效 NOR 锁存器，`S=R=1` 会把两个输出都拉低；同时撤掉两者后，最终状态没有可靠保证。实验从明确的置位或清零开始。

```sh
bash exercises/dff/check.sh sr
```

## 2．从 SR 变成 D 锁存器

在 [GateDFF.scala](GateDFF.scala) 的 `GateDLatch` 里给 SR 加一层输入控制。`en=0` 时使 S、R 均为 0；`en=1` 时根据 D 只激活其中一个。把 SR 的 Q 接到模块输出。测试会在 `en` 持续为 1 时改变 D，再在 `en` 持续为 0 时重复操作。

```sh
bash exercises/dff/check.sh latch
```

## 3．让 Q 只在上升沿采样

在同一文件的 `GateDFF` 里串接两个 D 锁存器。主锁存器在时钟为低时打开，从锁存器在时钟为高时打开：

```text
被选中的输入 ──→ [主锁存器] ── M ──→ [从锁存器] ── Q
                    en = !CLK          en = CLK
```

先用手追踪一次：CLK 为低、D 从 0 变成 1，此时哪一个先变，M 还是 Q？当 CLK 升高后再把 D 改回 0，哪一个锁存器关着，使 Q 仍然为 1？

给主锁存器输入加一个选择器。复位时选 0；否则 `wen=1` 选外部 D，`wen=0` 选最终输出 Q。时钟照常送给两个锁存器。这个位置的复位是同步复位：拉高 reset 后，Q 在下一个上升沿更新为 0。

```sh
bash exercises/dff/check.sh dff
```

每条命令只运行指定层的测试；通过时分别显示 `PASS tb_sr`、`PASS tb_latch`、`PASS tb_dff`。实验用 Icarus 检查稳定输入下的数字逻辑功能。将来上板时，还需要检查目标器件的时钟和存储资源映射、建立/保持时间。这份练习可以独立于正在编写的 `RegFile.scala` 运行。

<details>
<summary>三层门级参考接线（做完再对照）</summary>

**NorSR** 中的两个门：

```systemverilog
nor (q,  r, qb);
nor (qb, s, q);
```

**GateDLatch** 中的输入控制：

```scala
sr.s := en && d
sr.r := en && !d
q := sr.q
```

**GateDFF** 中的主从与数据接线：

```scala
master.en := !clock.asBool
slave.en := clock.asBool
master.d := Mux(reset.asBool, false.B, Mux(io.wen, io.d, slave.q))
slave.d := master.q
io.q := slave.q
```

</details>
