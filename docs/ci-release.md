# GitHub 云端构建与发布

仓库为 `7788dev/PandaTv`。工作流使用 GitHub 托管的 Windows、Ubuntu 和 macOS 机器，无需开发电脑在线。配置提交并推送到默认分支后生效。

## 平时提交（质量门槛 CI）

推送 `master` 或提交 Pull Request 自动运行 [CI](../.github/workflows/ci.yml)，按变更路径只触发受影响平台（纯文档提交直接跳过构建），全部复用唯一的[构建流程](../.github/workflows/build.yml)（`test-profile: ci`）：

- Ubuntu runner 运行 TypeScript、规则检查、单元测试和发布脚本测试。涉及 Android 手机、平板或 iOS 时，额外构建 `dist-mobile/`，通过两个 Playwright worker 运行 Chromium 与 WebKit 回归。涉及 iOS 时，Windows runner 还会使用旧版 WebKit 检查手机与平板的启动和布局。
- Windows、Linux 和 macOS 并行打包 NSIS `.exe`、`.AppImage` 与 `.deb`、`.dmg`。Linux 使用 `XZ_DEFAULTS=-T0` 并行压缩。macOS 在 `macos-26-intel` 上使用 ad-hoc 签名和 ULFO 压缩，常规 CI 构建 arm64，发布或勾选 `all-mac-archs` 时构建 arm64 和 x64。工作流验证 `codesign`、`_CodeSignature/CodeResources` 和 asar。macOS 首次安装时可能需要清理隔离属性。
- Windows 使用两个 worker 运行完整离线 E2E。Linux 和 macOS 检查播放、弹幕、应用更新、首页轮播及多种窗口尺寸下的设置与频道布局。macOS 还检查窗口控制按钮与播放器的间距。工作流使用稀疏检出跳过历史大文件，TV 保留黄金用例所需的 `docs/evidence/manifest-*.m3u8`。Electron 和 electron-builder 按依赖版本缓存。
- Android 手机 / 平板（`android/`）：先运行 `npm run build:mobile` 打包统一 React 移动端前端并注入 `android/app/src/main/assets/web/`，再在 JDK 21 + Android SDK 37 环境下执行 `testDebugUnitTest`、`lintRelease`（`NewApi` 致命检查，保持 `minSdk = 24`）与 `assembleRelease`，并校验 APK 内的 `assets/web/index.html`、默认线路清单、原生/JavaScript 依赖许可。
- iPhone 与 iPad 使用 `macos-26` ARM runner。每台 runner 构建移动端前端并同步至 `ios/App/WebBundle/`。[原生验证脚本](../ios/ci/test.sh) 准备本机 HTTPS 服务并生成 Xcode 工程。`simulator` 模式将手机和平板分配到两台 runner，各自编译一次，按可用的 iOS 主版本依次测试对应机型。完整 `PandaTests` 覆盖方向切换、代理、真实媒体解码、生产前端启动与布局。结果、截图和日志分别存放在 `ios-test-results-phone` 与 `ios-test-results-tablet`。冷启动、安装临时测试根证书和执行测试都有独立时限，测试私钥留在临时目录。
- 手动触发时，`unit` 模式在 macOS 上执行 `PandaCoreTests`，使用同一 HTTPS 夹具，编译和测试各限时 3 分钟。临时 CA 公钥证书仅用于测试连接，保留 URLSession 的域名和证书校验。`none` 模式生成工程并校验打包。每次只生成一份兼容 iPhone 和 iPad 的未签名 arm64 真机 IPA（`UIDeviceFamily = [1, 2]`，最低系统 15.0）。模拟器模式由手机任务负责打包，发版等待两种设备的测试都通过。
- Android TV（`tv/`）：先运行 `npm run build:tvbox` 构建随包的 QuickJS WASM host，再使用 JDK 21 和项目指定的 Gradle / Android SDK 校验双端黄金向量、运行单测和兼容性 lint、构建 release APK。检查 APK 的 `minSdk = 21`，签名构建还会校验 Android 5.0 所需的 v1 签名。
- 安装包上传到该次 Actions 运行的 Artifacts（`windows-dist`、`linux-dist`、`macos-dist`、`tv-dist`、`android-dist` 保留 14 天，`Panda-iOS-unsigned` 保留 30 天，测试诊断和截图保留 7 天）。自动 CI 的 APK 包标为 `-unsigned.apk`，仅供编译检查，不能作为正常安装包使用。

各端安装包校验会检查随包附带的 `play-sources.json` 与仓库中的清单一致。应用运行时从 jsDelivr 刷新清单，下载失败时使用本机缓存或随包清单。

云端安装依赖使用官方 npm、Google Maven、Maven Central 与 Gradle 分发服务。只在临时 runner 上调整镜像地址，不修改仓库的本机镜像配置；npm 版本和 integrity 校验值沿用锁文件。

## 手动获取新包

GitHub → Actions → **CI** → **Run workflow**，选择分支，可按需勾选单个或多个平台、`all-mac-archs`、`ios-test-mode`（`unit` / `simulator` / `none`）以及 **signed-tv** / **signed-android** 使用发行签名。成功后下载 `windows-dist`、`linux-dist`、`macos-dist`、`android-dist`、`tv-dist` 和 `Panda-iOS-unsigned`。iOS / iPadOS IPA 需自签后侧载安装到 iPhone / iPad。

等价命令（在已有新代码的分支上）：

```powershell
gh workflow run ci.yml --ref feat/mobile-unified-client
gh run list --workflow ci.yml
gh run watch <run-id> --exit-status
gh run download <run-id> --dir release/cloud
```

## 正式发版

1. 只修改根目录的 [`versions.json`](../versions.json)：`desktop`、`android`、`tv`、`ios` 各自定义版本号，Android TV 和 Android 手机 / 平板同时维护 `versionCode`，iOS 维护 `buildNumber`。Gradle 工程直接读取该文件；`npm run versions:sync` 会将桌面镜像版本写入 `package.json`、`package-lock.json`，并将 iOS 版本写入 `ios/project.yml`。`npm run build` / `npm run build:mobile` / `npm run dev` 会自动先同步。各端版本独立，发布标签跟随桌面版本。
2. 提交、推送代码，等待该提交的 CI 通过。
3. 为已验收的提交创建并推送与新桌面版本对应的标签：

   ```powershell
   $releaseVersion = node -p "require('./versions.json').desktop.version"
   git tag -a "v$releaseVersion" -m "Panda $releaseVersion"
   if ($LASTEXITCODE -eq 0) { git push origin "v$releaseVersion" }
   ```

4. [Release 工作流](../.github/workflows/release.yml)定位为**正式发版打包**（`test-profile: release`）：
   - 桌面端在三平台重新编译并执行 asar 与核心冒烟验证；
   - Android TV、Android 手机 / 平板与 Universal iOS / iPadOS 根据上一个公开 Release 以来的源码、依赖和各端版本变化决定构建范围。仅提高桌面版本时，其他端已有对应安装包与 `SHA256SUMS.txt` 即可复用，发布时执行 `sha256sum --check --strict`。也可在 `workflow_dispatch` 勾选 `rebuild-tv` / `rebuild-android` / `rebuild-ios` 重新构建。iOS 打包校验 IPA 内的版本和构建号均与 `versions.json` 一致。
   - 最终由 `scripts/ci-release.mjs checksums` 核验全部八个安装包并生成新的 `SHA256SUMS.txt`，上传至草稿 Release 全部成功后公开。

Release 附件为：
- `Panda-<桌面版本>-Setup.exe`
- `Panda-<桌面版本>-linux-x86_64.AppImage`
- `Panda-<桌面版本>-linux-amd64.deb`
- `Panda-<桌面版本>-mac-arm64.dmg`
- `Panda-<桌面版本>-mac-x64.dmg`
- `Panda-TV-<TV版本>.apk`
- `Panda-Android-<Android版本>.apk`
- `Panda-iOS-<iOS版本>-unsigned.ipa`
- `SHA256SUMS.txt`

标签与源码版本不符、任一构建或检查失败、缺少签名密钥或缺少附件时均不能发布。先上传到草稿，全部上传成功后公开。已公开的版本不自动覆盖。

## Android 签名（TV 与移动端）

在仓库 **Settings → Secrets and variables → Actions** 配置以下 repository secrets；不得把值写入源码、日志、Issue 或附件：

| Secret | 内容 |
| --- | --- |
| `TV_KEYSTORE_BASE64` | 现有 `tv/.keystore/release.jks` 的完整 Base64 |
| `TV_STORE_PASSWORD` | 原 keystore 的 storePassword |
| `TV_KEY_ALIAS` | 原 keyAlias |
| `TV_KEY_PASSWORD` | 原 keyPassword |
| `ANDROID_KEYSTORE_BASE64`（可选） | 独立移动端签名 keystore（未配置时自动复用 `TV_*` 同一开发者密钥） |
| `ANDROID_STORE_PASSWORD` / `ANDROID_KEY_ALIAS` / `ANDROID_KEY_PASSWORD`（可选） | 对应移动端签名参数 |

TV 必须复用原密钥，工作流核对既有证书 SHA256 `d49e8eaee47712b2dac54444ef627d53fd2bf302ddc67ecdcbd3d8d695073fcd` 以保持覆盖升级能力。签名配置只存在于本次 runner，结束时清理，不上传到 artifact。普通自动 CI 不使用签名密钥，外部 fork PR 也不需要 secret。

## 验证边界

云端 CI 的 Electron 回归使用离线 fixture 检查 UI、布局与本地媒体控制；移动端与平板端通过编译后的 `dist-mobile/` 前端包结合轻量原生外壳单测（Android JUnit 4 `LocalProxyServerTest` + iOS XCTest `PandaShellTests`）与打包校验（APK `assets/web/` 与 IPA `UIDeviceFamily = [1, 2]` / `MinimumOSVersion = 15.0` / `WebBundle/index.html`）守门。TV 导航、焦点和播放分别用 [导航脚本](../scripts/verify-tv-navigation.py)、[动效脚本](../scripts/verify-tv-motion.py) 与 [播放切换脚本](../scripts/verify-tv-playback-transitions.py) 核验。

本地运行 `npm run test:release` 检查发布脚本。具体版本的构建和发布结果以对应提交的 [Actions 记录](https://github.com/7788dev/PandaTv/actions) 为准。
