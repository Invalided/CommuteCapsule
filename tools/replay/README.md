# Offline replay

Feeds recorded traces into the pure decision logic in
`app/src/main/java/com/busnotice/commute/engine` and writes the decisions made
for each day as JSON. The engine currently covers metro station entry, train
boarding, arrival prediction from the eNB sequence, alighting, and the transfer
alert. Surface-leg boarding is taken from the recorded trace (open loop).

Build and run:

    JSON_JAR=/path/json.jar KOTLINC=/path/kotlinc tools/replay/build.sh
    java -cp build/replay/replay.jar:/path/json.jar:/path/kotlin-stdlib.jar \
        ReplayKt <trace-dir> <trips.json> <out.json>

`trips.json` describes each trip (trace key, active hours, legs with boarding
and alighting coordinates, default ride minutes, underground tracking areas).
It is local configuration and is not committed.

Known differences from the on-device service: the next train is estimated as
four minutes after station entry, transit card taps and partial-route joins
are not modelled, and step-count based alighting is not available for
historical traces.

Scores are produced by `tools/replay_eval`.

## HMM 模式

追加参数 `hmm` 时，地铁段启用沿线隐马尔可夫跟踪（`engine/MetroHmm.kt`）：

- 沿线模型 `MetroLine` 仅由当天之前的乘车记录学习：按到终点剩余时间排列地下基站，至少需要 3 趟且终点稳定。
- 隐藏状态为列车所在沿线位置，观测为服务基站；相邻位置允许切换误差，无观测时按典型行驶时间推进。
- 影响的判断：到站时刻预测、换乘提醒提前量（150 秒）、「基站长时间不变即下车」的否决、到达终点位置后的下车判定。
- 不带 `hmm` 参数时输出与规则版完全一致，可用于对照。

```
java -cp build/replay/replay.jar:json.jar:kotlin-stdlib.jar ReplayKt <轨迹目录> <行程配置.json> out_hmm.json hmm
```

## 地铁上车判定

默认与 App 一致：由当天之前的乘车记录学习上车站驶离模型（`engine/MetroBoard.kt` 中的 `DepartModel`），候车期间以基站序列判定列车驶离；历史不足或从沿途其他车站进站时退回规则。追加 `rules` 时不学习该模型，只用定位（须有第二证据）、加速度、磁场与时间规则，用于对照。

## 卡尔曼模式

追加 `kf`（可与 `hmm` 组合为 `hmm,kf`）时，地面段换乘提醒启用一维卡尔曼滤波（`engine/KalmanTrack.kt`）：

- 状态为到换乘点的直线距离与接近速度；以 GPS 为主，忽略最近 60 秒内有 GPS 时的网络定位，偏差超过 3σ 的观测丢弃。
- 剩余时间由「距离 → 剩余时间」经验曲线 `DistProfile` 给出（仅由当天之前的 GPS 记录学习，至少 3 天）；不足时按限幅后的速度估算。
- 估计剩余时间不超过 150 秒即发出换乘提醒；最后一次采纳的定位超过 3 分钟则不使用滤波结果。
- 不带 `kf` 时输出不变。


## 打分

`Score.kt` 从原始记录推出每趟的标准答案，并分别计算回放引擎与手机当时实际判定的误差：

```
java -cp build/replay/replay.jar:json.jar:kotlin-stdlib.jar ScoreKt <轨迹目录> <行程配置.json> <回放输出.json> <评分输出.json>
```

标准答案只取原始信号，不依赖任何判定逻辑：

| 项目 | 来源（按优先级） |
|---|---|
| 进站 | 连续地下区号时段的开始 |
| 列车开出 | 地下沿线基站首次离开起点站基站集合；其次为首个远离起点站 2 公里的定位倒推 |
| 到站 | 首次出现终点站基站 |
| 出站 | 地下时段后首个地面区号；其次为出站口 500 米内的定位；再次为出站刷卡 |
| 公交上车 | 连续两条 GPS 车速不低于 4 m/s |
| 到达地点 | 首个进入目标点 300 米内的定位 |

误差为「判定时刻 − 标准答案」；提醒项为提前量「标准答案 − 提醒时刻」，负数表示晚到。汇总给出绝对误差中位数与 P90，提醒项给出提前量中位数、晚到次数与过早次数（提前超过 5 分钟）。中位数只反映典型的一趟，须与 P90、晚到与过早次数一并判断。

行程配置中可选的 `truth` 字段：

- `lineEnbs`：沿线地下 4G 基站号范围 `[起, 止]`
- `originEnbs`：起点站基站号，离开即视为列车开出
- `termEnbs`：终点站基站号，按优先级排列
- `arrivePoint`：最后一段的到达点（`lat`、`lng`）

未配置基站时，列车开出改用定位推断，到站不计分。行程配置含真实坐标与基站号，仅保存在本机，不进仓库。
