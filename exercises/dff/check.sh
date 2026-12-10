#!/usr/bin/env bash
set -euo pipefail

lab_dir=$(cd -- "$(dirname -- "$0")" && pwd)
stage=${1:-}
case "$stage" in
  sr|latch|dff) ;;
  *) echo "用法: bash exercises/dff/check.sh {sr|latch|dff}" >&2; exit 2 ;;
esac

build_dir="$lab_dir/../../build/dff-gates/$stage"
mkdir -p "$build_dir"
cd "$build_dir"
if [[ "$stage" == sr ]]; then
  inputs=("$lab_dir/rtl/NorSR.sv")
else
  scala-cli run "$lab_dir/GateDFF.scala" --server=false --main-class EmitGateExercise -- "$stage" "$PWD"
  inputs=(-f filelist.f)
fi
iverilog -g2012 -s "tb_$stage" -o test.vvp "${inputs[@]}" "$lab_dir/gate_dff_tb.sv"
vvp test.vvp
