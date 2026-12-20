# 陪练棋盘 · Web 移植版

把 Android 六合一棋类 App [yezitotempeace/peilian-qipan](https://github.com/yezitotempeace/peilian-qipan)
（AGPL-3.0，上游 commit `352b548db156968cbb7c6c270901361e7f2c5166`）移植为
Docker 可部署的 Web 版：单容器 Java 后端（零第三方依赖）+ HTML5 Canvas 前端，
部署步骤见 [DEPLOY.md](DEPLOY.md)。

## 六个游戏

| 游戏 | 实现 |
|---|---|
| 围棋 | 9/13/19 路，KataGo B10（model_b10c128）三档：快 30 visits/2s、普通 80/4s、强 200/10s 双封顶；停一手/悔棋/认输，中国规则数子判胜负 |
| 五子棋 | 13/15/19 路，禁手开关；15 路走 Rapfi 引擎（arm64），其余/无 Rapfi 时走内置 AI |
| 象棋 | 内置纯 Java AI 三档（见下方差异说明），合法着法高亮、将军提示、悔棋 |
| 军棋 | 暗棋（自动布阵+交换调整）/翻棋两种模式，三档 AI，铁路/行营/山界/大本营规则与原版一致，敌方未亮出的子不下发到浏览器 |
| 2048 | 纯前端，方向键/WASD/滑动，撤销，最高分本地保存 |
| 数独 | 简单/普通/困难，服务端按种子出题与校验（答案不下发），笔记模式、检查、提示 |

规则与 AI 逻辑直接复用上游 `src/com/autogo/` 的纯 Java 类
（Board/GomokuBoard/XiangqiBoard/JunqiBoard/SudokuGame/JunqiAI/XiangqiAI/
LocalGomokuAI/GtpEngine/RapfiGomokuEngine 等，保留 AGPL 头），
新增代码在 `src/web/`（HTTP 服务+JSON）与 `web/index.html`（前端）。

## 与原版的差异（如实列出）

- **象棋引擎换了**：原版三档都走象眼（ElephantEye）UCCI 引擎；本移植改用上游
  自带的内置纯 Java `XiangqiAI`，避免象眼在 Linux arm64 上的编译不确定性。
  棋力弱于象眼，强档约 6 秒封顶。
- **围棋只有 B10 一档权重**（按需求，流畅优先），没有原版的 b6/b18 可选。
- **未移植**：逐手复盘/胜率曲线、棋谱文件导入导出、自动对弈、学习你的习惯
  （军棋/五子棋/象棋的经验库）、残局/题目练习、黑白棋、主题与全屏设置、
  更新检查。2048/数独无难度以外的原版细节（如数独笔记自动清除）未做。
- **对上游代码的两处补丁**（文件内有注释）：`XiangqiAI` 上游节点预算只声明
  未使用，强档实测 >120 秒不返回，本版执行预算+时间封顶；
  `LocalGomokuAI` 强档参数实测约 15 秒/手，本版调低保证流畅。
- 无账号、无存档：对局状态在浏览器内存里，刷新即重开（数独/2048 最高分除外）。

## 许可

整体 AGPL-3.0（见 LICENSE），第三方组件见 THIRD-PARTY-NOTICES.md
（KataGo MIT、Rapfi GPL-3.0；象眼未随本包分发）。
**自己用没问题；若公开提供给他人使用，AGPL 要求同时提供本改版的完整源码。**
