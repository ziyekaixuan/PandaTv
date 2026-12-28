# Panda 测试指南

在仓库根目录使用 Node.js 24 和 npm，首次运行先执行 `npm ci`。下文用 PowerShell 举例。

## 日常修改与选测

```powershell
npm run test:smart -- --changed --list
npm run test:smart
npm run test:smart -- --quick
npm run test:smart -- --all
```

首个 `--` 后是 [test-smart](../scripts/test-smart.mjs) 的参数。`--list` 只打印计划中的命令和设备 profile（JSON）。三种模式互斥。

| 模式 | 执行范围 |
| --- | --- |
| `--changed`（默认） | 按 Git 已暂存、未暂存和未跟踪文件选测。没有命中时（如仅改文档）提示后正常退出。手动指定范围或设备时按指定项执行。 |
| `--quick` | 默认用 1 个 worker 跑全部 Vitest 用例，等同 `npm run test:quick`。可指定 `unit`、`release`、`search`、`player` 的本地检查。与浏览器、设备、`--perf`、标题过滤及透传参数互斥。 |
| `--all` | 依次跑 Vitest、脚本测试、TV 一致性检查、桌面 fixture、桌面 live、移动 Web 和三种设备。指定 `--profile` 可限定其中的设备。 |

只改 Vitest 用例时直接跑改动的文件。路由、搜索和播放器改动按功能筛选，`e2e/*.live.*` 触发真实网络测试。`scripts/` 下的 `.mjs`、`.cjs` 和 `configs/test-devices*` 触发脚本测试。

共享规则、校准数据、TV 测试向量及其导出脚本、输入夹具和对应资源的改动会触发一次 `tv-parity`。移动端夹具 `e2e/mobile-fixture.ts` 的改动会触发移动 Web 测试，CI 同时选中 Android 和 iOS。

设备也会按路径选中。`android/` 或 `src/mobile/window.ts` 选手机和平板，`src/mobile/bridge.ts` 和 `src/mobile/native-bridge.ts` 选手机，`tv/`、`src/tvbox-runtime/` 或 `src/shared/rules/` 选 TV，`e2e/android.device.spec.ts` 选全部三种。

## 手动选择范围

`--scope` 与 `--platform` 同义，`--profile` 与 `--device` 同义。均可重复，支持空格或 `=` 传值。

| `--scope` 值 | 覆盖内容 |
| --- | --- |
| `unit`、`release` | 分别跑全量 Vitest 和 `npm run test:release`（构建、发布、测试工具等脚本测试）。 |
| `search`、`player` | 相关单测及按标题筛选的桌面 fixture 和移动 Web。可叠加 `--platform desktop` 或 `--platform mobile` 限定平台。 |
| `desktop` | Electron 离线夹具（`test:e2e:fixture`）。 |
| `live` | Electron 真实网络用例（`test:e2e`），串行执行。 |
| `mobile` | Chromium 和 WebKit 跑移动 Web 离线夹具（`test:e2e:mobile`）。运行时专属用例在另一浏览器跳过。 |
| `tv-parity` | 校验 TV 资源及测试向量，构建 TVBox，再执行 TV 单测、发布版 lint 和发布构建。可独立于设备运行。 |
| `device` | 跑 Android 设备冒烟，默认 `tv`、`mobile`、`hd`。单独写 `--profile mobile` 即只测手机设备。 |

```powershell
npm run test:smart -- --scope search --platform desktop
npm run test:smart -- --scope player --list
npm run test:smart -- --quick --scope player
npm run test:smart -- --scope mobile
npm run test:smart -- --profile tv --profile mobile
npm run test:smart -- --scope=player --platform=mobile -g 'fullscreen lock' -- --project=mobile-chromium
```

`-g` / `--grep` 用标题正则替换功能默认过滤器。第二个 `--` 后的参数原样透传。两者仅作用于选中的桌面和移动 Web Playwright 命令。

直接运行 `test:e2e*` 前需备好产物。`test:smart` 按选中平台自动准备。

- 桌面执行 `build:bundle`，或用 `PANDA_E2E_EXECUTABLE` 指向已安装的可执行文件。fixture 缺少 `.tmp/quality-fixtures/media/720/playback.mp4` 时执行 `test:media`（需 Python 和 FFmpeg，可用 `imageio-ffmpeg` 提供 FFmpeg）。
- 移动 Web 校验 `dist-mobile/`，失效时执行 `build:mobile`，或用 `PANDA_E2E_MOBILE_BUNDLE` 指向已有产物。首次使用先执行 `npx playwright install chromium webkit`。

## Android 设备与本机覆盖

```powershell
npm run device:list
npm run device:prepare -- --profile mobile --serial '<ADB 序列号>'
npm run device:prepare -- --profile mobile --index 7 --no-start
npm run device:prepare -- --profile hd --auto-create
npm run device:smoke
npm run device:smoke -- --profile hd
```

`device:list` 列出合并配置、MuMu 实例和直连设备。`device:prepare` 只准备设备，默认取 `PANDA_DEVICE_PROFILE` 或 `mobile`，启动后保持运行。`--profile`、`--serial` 和 `--index` 支持空格或 `=` 传值。索引须为非负整数。缺值、重复或未知参数会在查找设备前报错。`--no-start` 同时禁用启动和创建，`--auto-create` 在允许启动时显式开启创建。

`device:smoke` 等同 `test:smart -- --scope device`。设备就绪后用 JDK 21、Android SDK / Build Tools 37 构建并安装 QA Debug APK。TV 检查遥控焦点，手机和平板检查播放、全屏、锁屏、旋转和系统返回。平板还会连续收放频道筛选栏 5 次，检查海报位置能否复原，并单独记录交互帧间隔。测试结束只关闭本轮启动的 MuMu 实例。

| profile | 默认实例名 | 分辨率 / DPI | QA 包名 |
| --- | --- | --- | --- |
| `tv` | Panda TV QA | 1920×1080 / 280 | `app.panda.tv.qa` |
| `mobile`（`phone`、`android`） | Panda Mobile QA | 1080×1920 / 480 | `app.panda.mobile.qa` |
| `hd`（`tablet`） | Panda HD QA | 2560×1440 / 360 | `app.panda.mobile.qa` |

[公共配置](../configs/test-devices.json) 默认使用 Android 15。参照[本机示例](../configs/test-devices.local.example.json)，把差异写入 Git 忽略的 `configs/test-devices.local.json`，或用 `PANDA_DEVICE_CONFIG` 指向覆盖文件。下例将手机绑定到索引为 7 的 Android 12 实例。

```json
{
  "maxInstances": 2,
  "profiles": {
    "mobile": {
      "instanceIndex": "7",
      "androidVersion": "12",
      "resolution": { "width": 1080, "height": 1920, "dpi": 480 },
      "settings": { "max_frame_rate": 60, "vm_cpu": 4, "vm_mem": 6 },
      "autoCreate": false
    }
  }
}
```

- `resolution` 和 `settings` 按字段合并。`androidVersion` 可填主版本或 `"auto"`。可覆盖 `name`、追加 `aliases`，原名保留为别名。名称、别名和索引须跨 profile 唯一。关机实例会应用配置并按需改名。
- 用 `PANDA_ADB` 指向 ADB，Windows 可用 `PANDA_MUMU_HOME` 指向 MuMu 安装根目录。目标优先级为 `device:prepare` 参数、环境变量 `PANDA_DEVICE_SERIAL` / `PANDA_MUMU_INDEX`、profile 的 `serial` / `instanceIndex`。同级优先序列号。环境变量对本次命令的所有 profile 生效。
- 自动选择依次匹配 MuMu 正式名、别名、在线直连 ADB 设备，最后才创建实例。直连设备按电视特性识别 TV，其余按有效最小宽度识别平板（≥ 600 dp）或手机（< 600 dp）。自动匹配排除本地模拟器和回环地址。
- 默认允许启动和创建。可设 `autoStart: false`、`autoCreate: false` 或 `PANDA_MUMU_AUTO_START=0`、`PANDA_MUMU_AUTO_CREATE=0`。每种 profile 最多一个 QA 实例，总上限 3。`PANDA_MUMU_MAX_INSTANCES` 优先于 `maxInstances`，设为 0 仅复用已有实例。

**跳过与失败**

- `skipped` 记录原因并继续下一个 profile。缺少 ADB、无法列出设备、指定序列号离线或索引不存在、无匹配设备且无 MuMu、需要启动或创建但已禁用、创建达到上限时跳过。全部跳过也可正常退出。
- 配置或绑定冲突、Android 主版本不符、运行中的实例需要改配置、启动超时、构建安装、用例或关机失败都会报错。设备阶段逐项汇总，任一 `failed` 使最终退出码为 1。前面的单测、脚本或 Web 命令失败会立即中止后续步骤。

## 性能门禁

```powershell
npm run test:perf
npm run test:smart -- --scope mobile --perf
```

默认只把性能提示写入 `performance.issues`。`test:perf` 等同 `test:smart -- --scope desktop --perf`。`--perf` 设置 `PANDA_ENFORCE_PERF=1`，已通过的用例若无法读取页面探针或命中任一[门禁条件](../e2e/quality-performance.ts)，就会失败。该参数需要计划中包含桌面、移动 Web 或 Android 手机/平板设备命令，只有单测、脚本测试或 TV 设备范围时会直接报错。

- 输入到下一帧 p95 > 150 ms。
- 首次输入后帧间隔样本 ≥ 30 且 p95 > 25 ms，或最长帧间隔 > 80 ms（不限样本数）。
- 首次输入后出现长任务（运行时支持该观测时）。

桌面、移动 Web 和 Android 手机/平板 WebView 使用页面探针。交互后帧间隔从首次可信输入开始持续采集到用例结束，播放启动等后续阶段也会计入门禁。同一用例在同源页面刷新前后的输入、帧间隔和长任务会合并统计。每次刷新后从新页面的第一帧重新计时，避免把导航耗时算成卡顿。首次输入前的数据及 Android 原生启动耗时、帧数、卡顿帧和 PSS 仅供诊断。TV 仅采集原生指标。

定位卡顿时，先对照 `performance.worstFrame` 和 `performance.longTasks.longest` 的起点 `atMs` 与耗时 `durationMs`。`lastInput` 表示区间开始前的最近一次输入，`nearbyEvents` 列出区间内及前后 100 ms 的输入、路由、尺寸和媒体事件。支持长动画帧的运行时还会提供 `longestAnimation`，以及可用时的脚本位置和强制布局耗时。

按控件查看 `performance.events` 中的 `inputToFrameMs`，可以区分点击全屏、锁屏和解锁后各自等到下一帧的时间。该值从输入事件的时间戳算到下一次动画帧回调，屏幕旋转完成时间需另看 `resize` 事件。若页面在回调前就已跳转，该输入没有此字段。

Android 手机和平板的全屏用例播放 160×90、24 fps 的本地动态画面。在支持帧统计的 WebView 上，`android.videoFrames` 分别记录内嵌播放、进入全屏、锁屏操作、锁定期间播放、解锁和退出全屏各阶段的播放秒数、视频总帧数和丢帧数。计数器回退时跳过该段。这些数据用于定位掉帧，和页面动画帧、Android 窗口卡顿帧分开统计，不参与性能门禁。短片只能用于同条件回归，评估高清解码负载还需复测实际分辨率的视频。

## 失败证据与复现

先看 `.tmp/e2e-reports/<scope>-quality.json`，按 `cases[]` 的 `project`、`title`、`location`、`repeat`、`retry` 定位用例，查看 `errors`、`performance`、`android` 和 `evidence`。`findings` 统计出现失败或性能提示的测试尝试数。设备选择、跳过和构建结果看 `.tmp/e2e-reports/devices.json`。

| 报告中的 `<scope>` | 独立运行目录和常用证据 |
| --- | --- |
| `desktop-fixture` | `.tmp/quality-fixtures/runs/<run>/` 下的 `transport-calls.json`、`runtime-logs.json`、`media-events.json` |
| `desktop-build-live`、`desktop-packaged-live` | `.tmp/quality-live/<run>/` 下的 `playback-metrics.json`、`playback-live-progress.json` |
| `mobile` | `.tmp/playback-samples/<run>/playback-metrics.json` 和 `playback-metrics` 附件，见[播放观测与校准](playback-calibration.md) |
| `android-tv`、`android-mobile`、`android-hd` | `.tmp/device-runs/<run>/` 下的 `orientations.json` 和设备截图 |

失败时优先看运行目录的 `failure.json` 和 `failure.png`（截图及指标以实际采集为准）。HTML 报告默认在 `.tmp/playwright-report/<scope>/index.html`，失败附件在 `.tmp/e2e-results/<scope>/`。质量报告位于 `.tmp/e2e-reports/<scope>-quality.json`。移动 Web 可设 `PANDA_TRACE=1` 保留失败 trace。同范围重跑会覆盖项目报告。

本地成功后默认清理运行目录，失败时保留。CI 或设置 `PANDA_KEEP_TEST_ARTIFACTS=1` 可保留成功的桌面和移动 Web 样本。复现时将示例中的标题片段、项目或设备索引替换为报告里的值。

```powershell
$env:PANDA_KEEP_TEST_ARTIFACTS = '1'
npm run test:smart -- --scope desktop -g 'partial search crosses the desktop bridge' -- --repeat-each=3 --workers=1
npm run test:smart -- --scope live --grep 'real playback'
npm run test:smart -- --scope mobile -g 'fullscreen rotation' -- --project=mobile-chromium
Remove-Item Env:PANDA_KEEP_TEST_ARTIFACTS

$env:PANDA_MUMU_INDEX = '7'
npm run test:smart -- --profile mobile
Remove-Item Env:PANDA_MUMU_INDEX
```

## 清理临时文件

```powershell
npm run temp:status
npm run temp:prune -- --older-than=12h --dry-run
npm run temp:prune -- --older-than=12h
npm run temp:clean -- --dry-run
npm run temp:clean
```

`status` 列出各目录的数量和字节数。Playwright 启动时自动执行默认清理。`prune` 按修改时间清理满 7 天的受管运行目录和报告，`clean` 默认期限为 0。两者支持 `--dry-run` 预览和 `--older-than=` 指定期限（`ms`、`s`、`m`、`h`、`d`）。失败证据和环境变量保留的样本也会到期。

[清理脚本](../scripts/temp-manager.cjs) 只处理上述目录内可识别的条目。`.panda-temp.json` 标记 `keep`、其他主机运行中或本机进程仍存活的目录受保护。本机进程已退出但仍标记 `running` 的目录有 10 分钟宽限期。离线媒体缓存 `.tmp/quality-fixtures/media/` 可继续复用。
