# 电视直播源自动替换说明

## 背景

内置/开源直播 m3u 源会随时间失效（实测 2026-12-19：fanmingming 直连、jsdelivr 版 zbefine/YueChan、iptv-org raw 均已失效）。过去源失效必须改代码、重新打包发版。

## 机制（v2.6.0 起）

进入直播页时，App 后台执行两件事（不阻塞起播）：

1. **跨源频道索引**：并行拉取每个开源源的 m3u，按「频道名归一化」建立 `频道名 → 多个源地址` 的映射。
   - 优先读本地缓存 `filesDir/live_cross_index.json`（重启免拉取）；索引 12 小时内不重复重建。
   - 每个频道最多保留 12 条候选地址。
2. **在线源清单**：拉取仓库根目录的 `live_sources.json`，覆盖内置源列表并缓存到本地 `filesDir/live_manifest.json`。

### 播放失败自动换源（`autoSwitch`）

1. 先在本频道已有地址（含同 m3u 内 alts）里逐个试播；
2. 本频道地址全失败后，从跨源索引取**同名频道**的其他源地址补入，继续试播；
3. 跨源最多补试 **8 条**（`LiveCatalog.CROSS_LIMIT`）；
4. 全部失败才提示「所有开源源均不可用」。

屏幕所见频道保持不变——换的是「同一个频道的地址来源」，不是换频道。

## 后期维护源清单（无需发版）

源失效时，只需编辑仓库根目录 `live_sources.json` 的 `sources` 数组并推送到 `main`：

- `id`：唯一标识；`name`：直播页展示名；`url`：m3u/m3u8 地址。
- GitHub 源建议统一走 `https://gh-proxy.com/https://raw.githubusercontent.com/...` 镜像（机顶盒直连 raw 常失败）。
- App 下次进入直播页会自动拉取覆盖，无需改代码、无需发版。

验证源是否可用：`curl -sL <url> | grep -c '^#EXTINF'`（>0 即含频道）。

## 兼容性

- Android 4.4 (API 19)：跨源拉取在 `httpGetOnce` 注入了 TLSv1.2 兼容工厂（与百度语音识别同样的处理），可连 https 源。
- 索引重建在后台守护线程执行，拉取失败自动跳过该源；无网络时用本地缓存或内置源池。
