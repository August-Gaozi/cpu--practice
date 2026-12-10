//> using scala 2.13.18
//> using dep org.chipsalliance::chisel:7.15.0
//> using plugin org.chipsalliance:::chisel-plugin:7.15.0
//> using options -language:reflectiveCalls -deprecation -feature -Ymacro-annotations

import chisel3._

class SingleCycleCPU extends Module {
  // 第一步：从 0x80000000 取 addi x1,x0,7（0x00700093）。
  // 验收：解除复位后的第一个上升沿写入 x1=7，同时 PC 前进到 0x80000004。
}
