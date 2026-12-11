#!/bin/bash
# 挞控配方回放入口:run.sh <配方名> [--from-step N] [--local](默认设备侧回放 v2)
# 退出码:0=成功 1=某步失败 42=gate 人工步暂停 2=用法错误 3=通道错误
exec python3 "$(dirname "$0")/run.py" "$@"
