#!/usr/bin/env bash
# Why patch 0031 (freed KV cells are zeroed) exists, checked on an AMD RDNA3 or RDNA4 GPU: whether one WMMA instruction's
# result changes when only the values it multiplies by exact zeros change. Where it does, a masked KV cell's old
# contents move attention's rounding, and only zeroing the cells a sequence frees makes a request score the same after
# another as on a fresh cache. Reports what it sees and fails only if it can't build or run; the day it reports no
# change on every RDNA GPU Fornax4j supports, 0031 could go. No model is loaded; it takes a second.
# Needs hipcc and an RDNA3/4 GPU:  native/test/wmma_zero_operand.sh [gfx1151]
set -u
HERE=$(cd "$(dirname "$0")" && pwd); OUT=$(mktemp -d); arch=${1:-${HIP_ARCH:-gfx1151}}
hipcc --offload-arch="$arch" -O2 -w "$HERE/wmma_zero_operand_test.hip" -o "$OUT/t" -lamdhip64 \
    && "$OUT/t" && status=0 || { echo "wmma_zero_operand_test: could not build or run for $arch"; status=1; }
rm -rf "${OUT:?}"
exit $status
