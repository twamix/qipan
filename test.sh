#!/bin/bash
# VPS 上部署后冒烟测试：bash test.sh [端口]
set -u
PORT="${1:-8790}"
B="http://127.0.0.1:$PORT"
fail=0
check() { # 名称 期望子串 curl参数...
  local name="$1" want="$2"; shift 2
  local out
  out=$(curl -s --max-time 180 "$@")
  if echo "$out" | grep -q "$want"; then echo "OK   $name";
  else echo "FAIL $name -> $(echo "$out" | head -c 200)"; fail=1; fi
}
check "health" '"ok":true' "$B/health"
check "首页" '陪练棋盘' "$B/"
echo "围棋首手要等 KataGo 加载模型，可能几十秒…"
check "围棋 KataGo 应招" '"aiMove"' -X POST "$B/api/go" -d '{"size":19,"level":1,"aiColor":2,"wantAi":true,"moves":[[1,180]]}'
check "五子棋应招" '"aiMove"' -X POST "$B/api/gomoku" -d '{"size":15,"forbidden":false,"level":1,"aiColor":2,"wantAi":true,"moves":[[1,112]]}'
check "象棋应招" '"aiMove"' -X POST "$B/api/xiangqi" -d '{"level":1,"wantAi":true,"moves":[[7,1,7,4]]}'
check "军棋布阵" '"setupPhase":true' -X POST "$B/api/junqi" -d '{"seed":42,"flip":false,"level":1,"phase":"setup","swaps":[],"moves":[],"wantAi":false}'
check "军棋应招" '"aiMove"' -X POST "$B/api/junqi" -d '{"seed":42,"flip":false,"level":1,"phase":"battle","swaps":[],"moves":[[6,0,5,0]],"wantAi":true}'
check "数独出题" '"givens"' -X POST "$B/api/sudoku/new" -d '{"diff":1,"seed":12345}'
[ $fail -eq 0 ] && echo "全部通过" || echo "有失败项，看上面 FAIL"
exit $fail
