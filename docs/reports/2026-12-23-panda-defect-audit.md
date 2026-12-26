# Panda 缺陷审计报告

日期：2026-12-23（Asia/Shanghai）  
审计基线：工作区提交 `47a45e0` 加上当前未提交修改。未执行 reset、清理或覆盖用户文件。

## 1. 审计目标与覆盖范围

本次审计覆盖用户反馈中的长按二倍速、片源存在但搜索不到、演员搜索，以及桌面、移动端和 Android TV 的共有播放与元数据路径。

覆盖目录包括 `src/main/`、`src/shared/`、`src/renderer/`、`src/mobile/`、`tv/app/src/main/`，以及 Android/iOS 壳、构建脚本和发布脚本。运行证据保存在 `.tmp/panda-audit-1223-01a2/`。

未能现场验证完整的第三方 DRPY/TVBox 组合、所有 Android 厂商 WebView、iOS 真机网络栈，以及生产环境随时间变化的所有公网来源。没有小米 17 真机、iOS 真机或 macOS/Xcode 环境，这些边界列为待验证风险。

## 2. 核心目标、假设与架构

Panda 是跨平台影音播放器。它从公开元数据和多个可配置片源获取作品，支持按片名或演员查找，展示详情和可用集数，并在播放失败时切换线路。播放状态还要支持用户倍率、长按临时 2 倍速、进度恢复、HLS 音视频校验和本地记录。

关键事实和约束如下。

1. 豆瓣搜索、人物作品页和作品详情页有不同的可用性边界。搜索可以返回 0，人物作品页可以成功，详情接口仍可能返回 403。
2. 片源目录是播放和元数据搜索的补充来源。目录返回的豆瓣 ID 只能作为线索，最终结果必须用公开人物或作品数据交叉验证。
3. `playbackRate` 可能被 WebView、布局变化或其他代码异步改写。长按状态必须在整个接触期间保持不变量。
4. HLS 主清单声明的必需音轨必须存在且可读取。只有音轨声明不能证明媒体可播放。
5. 空目录可能表示“确实没有片源”，也可能表示“请求失败”。失败状态不能进入可复用成功缓存。
6. “动画”是媒介分类，不等于剧集。无集数编号的动画电影应保持单片播放。

主要数据流是：搜索输入进入桌面或移动 DoubanDataSource，经过主搜索、标题词典、suggest、已保存目录和目录补充线索。目录线索经过人物 suggest、人物作品页和 ID/标题交叉验证后形成结果。详情 403/404 或可重试网络错误时使用已知目录记录。播放服务并发探测启用线路，建立 episode catalogue，解析 HLS/MP4，并把可恢复失败交给下一条线路。TV 端由 DoubanDataSource、Filmography、PlaybackService 和 Compose 搜索屏幕实现同一套约束。

## 3. 已确认的缺陷及修复结果

以下问题均在静态审查中确认，并通过代码修复和回归验证。触发条件描述的是修复前行为，当前工作区为修复后状态。

### P1 长按二倍速会被异步事件恢复为原速

- **位置**：`src/renderer/player-gestures.ts` 的长按计时器、resize/ratechange 处理和 `cancel` 状态，当前约第 71–79、118–127 行。
- **触发与复现**：移动端进入全屏，按住画面超过 400 ms，在按住期间触发 resize 或 ratechange。旧实现从 2 倍恢复到原速，修复后接触期间保持 2 倍，松手恢复原倍率。
- **根因**：旧实现只在计时器中写一次 `playbackRate`。异步事件随后改变倍率或取消手势，造成“手指仍按住”和“视频倍率”状态分离。
- **影响**：移动浏览器、Android WebView 和发生布局重排的全屏场景。
- **证据**：`hold6.log`、`after1.log` 的 Chromium/WebKit 回归通过。`android-native-hold.log` 记录 `hold-start rate=2`、`hold-end rate=2`、`released rate=1`，媒体时间/墙钟比为 `2.000`。
- **修复与验证**：保存原始 playbackRate/defaultPlaybackRate，长按成立后监听 ratechange 维持 2 倍，释放、失焦、隐藏、暂停和清空媒体时恢复。专项测试和 Android 原生触控测试均通过。

### P1 片源目录存在时标题搜索因 Douban 主搜索为空而漏掉作品

- **位置**：`src/main/data/filmography.ts`、`src/main/data/douban.ts`、`src/mobile/douban.ts`，TV 对应 `tv/app/src/main/java/app/panda/tv/data/Filmography.kt` 和 `DoubanDataSource.searchResults`。
- **触发与复现**：搜索“你却爱着一个他”，主搜索返回空，目录返回豆瓣 ID `38530785`。旧版本无结果，修复后返回 `db-38530785` 并可播放。
- **根因**：旧路径把一个接口的空响应当作作品不存在，没有区分元数据搜索故障与作品事实，也没有使用已有目录的稳定 ID。
- **影响**：只被片源目录收录、但 Douban 搜索暂时漏检的作品。
- **证据**：`public9.log` 记录主搜索 0 条、catalogue 返回 `38530785`、人物作品接口返回同一作品。`desktop-target10.log`、`live10.log`、`coldAfter.log` 和移动 Chromium/WebKit 回归证明修复后搜索及播放成功。
- **修复与验证**：目录返回 `CatalogueCredit` 作为线索，再以人物 suggest、人物作品页、ID 和标题归一化验证。目录文本不会直接伪装成作品卡片。桌面、移动和单元测试通过。

### P1 从演员列表进入的作品在详情 403 时显示加载失败

- **位置**：`src/main/data/catalog.ts:13-34`，移动详情/目录读取路径，以及 TV `DoubanDataSource.detail`。
- **触发与复现**：从演员结果点击作品，让 `/rexxar/api/v2/tv/38530785` 返回 403。旧版本显示加载失败，修复后使用已知目录记录继续展示并播放。
- **根因**：旧流程把详情接口作为唯一权威，忽略前一步已确认的稳定 ID、标题和目录记录。403 只能说明该接口当前不可用。
- **影响**：受权限、限流、地区或临时策略影响的作品，尤其是演员入口。
- **证据**：`public9.log` 记录详情 403 与目录成功。`edgeAfter.log`、`actorOutageAfter.log`、`coldAfter.log` 记录故障场景通过。
- **修复与验证**：`readListedSubject` 对 403/404、网络错误、超时和可重试上游错误返回已知记录，对 403 做短期拒绝缓存。真正的不可重试输入错误仍抛出。对应单元和端到端测试通过。

### P1 空片源目录被缓存后重试仍复用旧空结果

- **位置**：`src/main/playback/service.ts`、`src/mobile/playback.ts` 的目录结果缓存、失败状态和重试入口。
- **触发与复现**：首次目录请求超时返回空数组，立即重试。旧版本继续读空缓存，修复后重新请求并恢复来源。
- **根因**：成功空目录和失败空结果共用缓存表示。失败状态冒充成功空集合，违反缓存状态不变量。
- **影响**：网络抖动或来源刚恢复时的播放恢复，用户会误以为没有片源。
- **证据**：`catalogueDesktopBefore.log`、`catalogueMobileBefore.log` 记录旧行为，`catalogueDesktopAfter.log`、`catalogueMobileAfter.log`、`playerRetryAfter.log` 记录重试恢复。
- **修复与验证**：区分成功空目录、部分目录和失败目录。失败/超时不进入可复用缓存，重试允许下一来源工作并保留短期失败退避。桌面 fixture 和移动播放测试通过。

### P2 演员资料故障连带隐藏已知参演作品

- **位置**：`src/main/data/filmography.ts:71-80`、`src/mobile/douban.ts`，TV `Filmography.kt:73-82`。
- **触发与复现**：已有标题结果时让人物 suggest 或作品页超时。旧版本清空结果或返回错误，修复后保留作品并只标记演员增强不完整。
- **根因**：把可选 enrichment 和主作品集合共用失败边界。单个人物失败也没有隔离到该人物。
- **影响**：人物接口限流或短时故障时的普通标题搜索和详情入口。
- **证据**：`personBefore.log`/`personAfter.log`、`actorOutageBefore.log`/`actorOutageAfter.log`，以及最终 Vitest、桌面、移动和 TV 测试。
- **修复与验证**：并发请求采用 all-settled/supervisor 语义，保留成功组并返回 incomplete/warning。只有没有任何主数据时才报告搜索失败。故障注入测试通过。

### P2 HLS 必需音轨缺失、为空或不可达仍被接受

- **位置**：`src/shared/hls.ts:6-14`、`src/shared/playback-rules.ts` 和 `src/mobile/playback.ts` 的播放准入。
- **触发与复现**：主清单声明 AUDIO 组，但默认 URI 缺失、空值或 HTTP 404。旧逻辑接受来源，修复后拒绝并切换线路。
- **根因**：音轨声明不是音轨可读取的充分条件，旧准入漏检 URI 和响应。
- **影响**：独立音轨 HLS 来源的自动选源和移动启动。
- **证据**：`probe5.log` 中 `audio 404`、`audio absent`、`audio empty` 三类测试均通过 fallback 断言，移动 Chromium/WebKit 回归通过。
- **修复与验证**：校验音轨组、URI 语法、相对 URL 和启动可达性。失败不写入成功线路缓存。404、空 URI、缺声明和有效音轨测试通过。

### P2 无编号动画电影被误判为多集内容

- **位置**：`src/shared/playback-rules.ts` 的类型/集数推断和 `src/mobile/playback.ts`。
- **触发与复现**：类型为动画、只有一条无编号 feature 的片源记录。旧版本出现多集化行为，修复后保持单片播放。
- **根因**：把媒介分类“动画”和剧集序列混为一谈，缺少可靠集数证据。
- **影响**：动画电影、特别篇和无编号单片。明确编号的动画剧集不受影响。
- **证据**：`probe5.log` 的 movie/anime fixture 和 `coldAfter.log` 中 Chromium/WebKit 的 `animated films with an unnumbered feature keep single-film playback` 均通过。
- **修复与验证**：只有可靠编号、连续片名或多条独立集数记录才建立剧集序列。无编号 feature 保持单片入口。专项测试通过。

## 4. 新增按演员搜索功能

功能已接入桌面、移动 Web Runtime 和 Android TV。演员姓名先严格匹配 celebrity 类型和人物 ID，人物作品页只保留演员/配音等角色，角色字段缺失时用作品 cast 交叉验证。主标题搜索为空时，目录只提供候选 ID，仍必须经过公开作品/人物数据验证。人物部分失败时保留成功人物和已有作品。

证据包括 `tests/filmography.test.ts`、TV `TitleSearchTest.kt`、`desktop-target10.log`、`mobile9.log`、`actorMobileAfter.log`、`actorTvAfter.log` 和 `android-actor.png`。

## 5. 待验证风险

### R1 Android TV 公网标题搜索有一个未闭环样本

TV 公网烟雾测试输入“你却爱着一个他”后显示“没有找到相关内容”，见 `tv-search-smoke.log`、`tv-search-failure.png` 和 `tv-search-failure.xml`。这证明该时刻测试包没有显示卡片，但不足以定性为确定性产品 bug。

当前缺少该次 `findCredits` 的实际请求、状态码、响应内容和启用线路信息。TV `PlaybackService.findCredits` 只取前两个启用来源，每个来源有独立 1900 ms 超时。线路慢、DNS/TLS 失败、返回无豆瓣 ID，或随后人物/标题交叉验证超时，都能产生同样的 UI。桌面和移动端对同一作品已经获得 `38530785` 并成功播放。

建议增加结构化诊断，记录启用来源、脱敏请求、状态、列表条数、解析出的 `vod_douban_id`、人物接口结果和过滤原因，再分别单独启用每条来源、延长超时并用离线 fixture 重跑。若两个来源都返回正确 ID 但最终仍为空，才升级为已确认 bug。

### R2 小米 17/HyperOS 4 Android 17 真机未验证

当前 Android 证据来自 Android 15 MuMu WebView，UA 为 Chrome 110。原生触控已证明该环境保持 2 倍，但不能完全代表目标真机的系统栏、旋转、触摸取消和厂商 WebView。需在目标真机验证全屏、系统栏隐藏、横竖屏、通知打断和恢复倍率。

### R3 iOS 15+ 真机未验证

iOS 壳只完成静态检查及已有 XCTest/发布脚本检查，没有本次目标设备的实机触摸和网络验证。需验证长按、页面隐藏、AirPlay、HTTPS loopback proxy 和旋转。

### R4 第三方自定义线路边界组合

默认线路、fixture 和部分 TVBox/DRPY 规则已有测试，但没有穷尽所有自定义脚本的异常响应、超大响应、慢插件和跨域音轨组合。这是扩展性风险，不是本轮已复现 bug。

## 6. 验证汇总

最终日志记录 Vitest 478 项、桌面 fixture 45 项、桌面公网 2 项、移动 Playwright 172 项（20 项按环境条件跳过）、release tooling 24 项、Android 28 项、Android TV 341 项通过。TypeScript typecheck、规则检查、版本检查、桌面/移动/TV 构建和 Android lint 通过。Android 原生长按媒体推进倍率为 2.000×，释放后恢复 1×。TV release APK 构建成功，测试包 SHA-256 为 `B27A2425BA546CA2E974A1768E85650F5BEA7D73455DD0F2578C251CC25094EE`。

早期 `Before` 日志中的失败用于证明缺陷曾经存在，不代表最终状态失败。所有证据目录和用户原有修改均保留，未创建提交。

## 7. 结论

本轮确认并修复了长按倍率状态、目录兜底搜索、详情 403 降级、空目录重试、演员资料故障隔离、HLS 音轨准入和动画单片判定七类真实缺陷，并完成按演员搜索适配。TV 公网空结果因缺少线路请求级证据，暂列待验证风险。

### P1 成龙搜索与演员页的参演作品为空

- **状态**：已确认并修复。
- **位置**：src/main/data/filmography.ts 的 filmographySearch、personWorkPage、collection；src/main/data/search.ts 的 searchPages；src/main/data/douban.ts 与 src/mobile/douban.ts 的 searchRows 接线。
- **触发与复现**：在移动端搜索“成龙”，或打开演员 ID 1054531。旧作品接口 celebrity/1054531/works?start=0&count=30 返回 HTTP 200、total: 0、空 works，旧逻辑将成功空响应当作完整作品集，因此搜索卡片只落入其他结果，演员页没有作品。
- **根因**：HTTP 成功只说明请求被处理，不能证明返回集合完整。客户端把空数组当作权威全集，没有检查人物新资料接口。新资料页提供结构化作品首屏，其作品集合分页接口后续页也会返回空，因此需要结合新人物页与带主演栏的搜索结果补齐，并按人物 ID/唯一姓名和完整演职员字段核验归属。
- **影响范围**：旧演员作品接口返回空集合、但新人物页或搜索卡片仍有可核对作品的演员。普通演员的非空旧接口仍沿原路径处理。
- **证据**：旧接口实测 total: 0；修复后 MuMu 上 searchResults("成龙") 返回演员 workIds 124 条；personWorks("1054531") 首屏返回 30 条、next: "f30"。搜索结果中的《望夫成龙》未因片名相似而进入成龙参演作品集合。
- **修复建议与结果**：已增加空列表 fallback，优先读取人物资料页“影视”集合，并用带完整演职员字段的扩展搜索补齐。演员兜底搜索最多读取 12 页，普通搜索分页上限保持 4 页。
- **验证方法与结果**：npm run typecheck 通过；npm test -- tests/filmography.test.ts tests/backend-quality.test.ts 通过（2 个文件、28 项）；npm run build:mobile、Android testDebugUnitTest assembleDebug 通过；MuMu ADB emulator-5560（SM-G9900，Android 15）安装运行验证通过。截图为 .tmp/panda-ui-preview/mumu-chenglong-after.png 和 .tmp/panda-ui-preview/mumu-chenglong-person-after.png。华为真机本轮不可用，未进行该设备验证。
