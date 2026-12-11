#!/bin/bash
# 挞控配方回放入口:run.sh <配方名> [--from-step N] [--local](默认设备侧回放 v2)
# 退出码:0=成功 1=某步失败 42=gate 人工步暂停 2=用法错误 3=通道错误
# --local 读树要 phone.sh:没设 TARTOP_PHONE_SH 时默认指到同仓库的 phone.sh
DIR="$(cd "$(dirname "$0")" && pwd)"
: "${TARTOP_PHONE_SH:=$DIR/../tools/phone.sh}"
export TARTOP_PHONE_SH
exec python3 "$DIR/run.py" "$@"
