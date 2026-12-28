# ChatGPT 代码审查报告 · 逐条核验反馈

- 核验基线：`Ibook/` HEAD `fe607bb`（工作区干净），对应 `starread/` 全量源码
- 核验方式：逐文件对照报告引用的行号与实现 + 本地运行 `./gradlew test`（`BUILD SUCCESSFUL`，45 tasks，现有 19 个测试文件全部通过）
- 总体结论：**报告质量高，17 条建议的代码事实全部属实，没有虚构问题**。其中 **11 条完全认可，6 条部分认可**（事实成立，但对建议方案、优先级或适用前提不认可）。另有 4 处报告未覆盖或口径需要修正的地方，见文末。
- 本次仅做审查反馈，未改动业务代码，未提交。

---

## 一、逐条核验

| # | 报告条目 | 结论 | 一句话依据 |
|---|---|---|---|
| 1 | 智能排版切换非原子 | **完全认可** | `ReaderViewModel.kt:204-220` 四次 DAO 写无 `withTransaction` |
| 2 | LAN 线程池队列无上限 | **完全认可** | `LanTransferServer.kt:59-69` `newFixedThreadPool` + 无界队列；`soTimeout` 在 `handleClient` 才设 |
| 3 | EPUB/TXT 缺少全局资源限制 | **完全认可（需调整阈值口径）** | `EpubParser.kt:94,333`、`TextLoader.kt:133` 无总量上限；`WARN_BYTES` 仅打日志 |
| 4 | 搜索循环内重复 `text.toString()` | **完全认可** | `ReaderViewModel.kt:608`；且 `search()` 无任务取消与查询版本校验 |
| 5 | 排版切换主线程计算 | **完全认可** | `ReaderViewModel.kt:196,206` `FormatOffsetMapper` / `tocGenerator.generate` 在 Main 执行 |
| 6 | 分页计算可能阻塞主线程 | **部分认可** | `ensurePlan()` 确在 Main 同步跑，但「异步布局 / generation ID」针对的是尚不存在的问题 |
| 7 | 进度保存可靠性缺口 | **完全认可** | `ReaderViewModel.kt:624-635` 1.5s 节流；仅 `onCleared()` 兜底 |
| 8 | 备份恢复缺输入规模与字段校验 | **完全认可** | `HomeViewModel.kt:139` `readBytes()`；`BackupManager.kt:131-166` 仅钳制数值；`export()` 非单快照 |
| 9 | 删除不是原子流程 | **部分认可** | 顺序确实是先删文件后删行，但不认可引入「待删除状态机」 |
| 10 | SAF 重授权身份问题 | **部分认可** | `takePersistableUriPermission` 失败被吞是真的；不认可内容哈希分层方案 |
| 11 | 迁移缺少自动化测试 | **完全认可** | 无 `androidTest`、无迁移测试；`app/schemas/.../1..6.json` 已齐备，补测成本低 |
| 12 | EPUB 目录同名文件误匹配 | **完全认可** | `EpubParser.kt:426-435` 尾段模糊匹配，无相对路径严格解析 |
| 13 | EPUB 图片缓存旧文件残留 | **完全认可（触发条件比报告窄）** | `TextLoader.kt:127-128` 目录仅取 URI 哈希；`EpubParser.kt:156` 命中即跳过 |
| 14 | XHTML 解析是简化实现 | **部分认可** | 事实准确，但属文件头已声明的非目标，不是待修缺陷 |
| 15 | `ReaderViewModel` 职责过重 | **部分认可** | 647 行属实；不认可现在拆 7 个组件，且分页算法层已独立于 Compose |
| 16 | Pager 双向同步需更多测试 | **部分认可** | 认可补交互测试；不认可为当前同步分页加 generation ID |
| 17 | `cleanupScope` 生命周期不清 | **完全认可** | `ReaderViewModel.kt:282,637-645` 无所有权、无错误处理的独立 IO Scope |

---

## 二、完全认可的条目与补充

### 1. 智能排版切换不是原子操作（P0）
`ReaderViewModel.kt:181-237` 中 `tocDao.clearForBook` → `tocDao.insertAll` → 逐条 `bookmarkDao.updateOffset` → `bookDao.setSmartFormat` 是四次独立事务。进程被杀或协程取消时确实会出现「目录已清空但新目录未写完」「书签一半新坐标一半旧坐标」「`smartFormat` 与目录坐标系不一致」。按「事务外算完全部结果 + 单个 `database.withTransaction` 落地 + 成功后才更新内存」改造是对的。

**报告遗漏的相邻缺陷**：`onSmartFormatToggled()`（`:164-167`）先执行 `setSmartFormat(enabled)` 改全局设置，再调 `switchSmartFormat(enabled)`。若本书切换失败，全局口径已经变了而本书仍是旧坐标系，与第 1 条叠加放大不一致。

### 2. LAN 线程池队列无上限（P0）
`Executors.newFixedThreadPool(6)` 底层是 `LinkedBlockingQueue` 无界队列；注释 `:225` 写「超出的连接在任务队列排队，由 soTimeout 自然释放」，但 `socket.soTimeout = SOCKET_TIMEOUT_MS` 在 `handleClient()` `:87` 才设置，**排队中的连接不受超时保护**，每个排队任务持有一个 Socket。另一处同样成立：`stop()` 只调 `pool.shutdownNow()`，没有关闭那些未开始执行、被丢弃的排队任务所持有的 Socket。改 `ThreadPoolExecutor + ArrayBlockingQueue + AbortPolicy` 并在拒绝/`shutdownNow` 路径关闭 Socket，判断正确。

### 3. EPUB/TXT 缺少全局资源限制（P0）
- `EpubParser.extractXhtml()`（`:307-343`）无累计字节上限，恶意 XHTML 可把 `StringBuilder` 撑到数百 MB；`TextLoader.loadEpub()`（`:133`）`input.copyTo(it)` 无原始大小上限；`TextLoader.load()` 的 `WARN_BYTES = 32MB` 只打日志不拦截。
- **「单图 20MB 上限」并非全路径成立**：`EpubCoverExtractor.kt:32-34,85-97` 先把 URI 全量复制到 `cacheDir/cover_$bookId.zip`，**复制完成后**才检查 `tmp.length() > 200MB`；封面图只用 `entry.size > 20MB` 判断（ZIP 头声明值，不是解压流实测），随后 `input.copyTo` 无流式上限。这条比报告说的更严重。
- **阈值口径需统一，不建议照搬报告表格**：`TextLoader` 注释明确产品边界是「≤20MB 级、32MB 起视为超界」，报告建议 TXT 50MB 反而宽于现有设计；`LanTransferServer.MAX_UPLOAD_BYTES = 128MB` 也与报告建议的 EPUB 100MB 冲突。应先定一个统一上限口径（例如 TXT 32MB / EPUB 100MB / LAN 上传 100MB），再在各入口一致执行，且实际读流计数而非只信 `entry.size`。
- 认可「XML 深度 / 目录项数量 / 取消检查 / 失败清理临时目录」这组加固方向。

### 4. 搜索重复全文复制（P1）
`ReaderViewModel.kt:608` 在 `while` 内每命中一次执行 `text.toString()`，200 条命中就是 200 次全书拷贝；提到循环外即可。同时 `search()` 每次都新起 `viewModelScope.launch`，旧任务完成后会覆盖新查询的结果，确实需要取消旧 `Job` + 更新前校验查询串。

### 5. 排版切换主线程计算（P1）
`FormatOffsetMapper(oldText.toString(), newText.toString())` 与 `tocGenerator.generate(newText.toString())` 都在 Main 上下文执行，几十万字会卡顿。把纯 CPU 部分移到 `Dispatchers.Default`、数据库写留在 Room 自身调度器，判断正确；与第 1 条的事务改造可一次完成。

### 7. 进度保存可靠性缺口（P1）
1.5s 节流 + `onCleared()` 兜底确实挡不住进程被直接杀死；目录跳转 `jumpTo()` 也走同一个节流函数，所以「关键操作立即保存」目前并未实现。另需防多个 `launch { bookDao.updateProgress(...) }` 乱序写入导致旧偏移覆盖新偏移（单一串行保存器或 Mutex 即可）。

### 8. 备份恢复规模与字段校验（P1）
`HomeViewModel.kt:139` `readBytes()` 无上限；`parseBackup()` 只做数值钳制，未校验 `format` 白名单、书籍/TOC/书签条数、`ord` 唯一性、`level` 深度、书名长度、偏移上限。`export()` 分三次读 DAO，无事务快照。解析在事务外、校验后再整体入库的改造方向正确。

> 但对「恢复时检测重复备份」持保留意见：备份按设计不含 URI、恢复后统一 `pending://<uuid>`，两份备份是否「同一批书」没有可靠判据；现有 `reauthorize()` 在用户选中已存在文件时已会合并（`:164-169`）。不建议为此增加自动去重逻辑。

### 11. 数据库迁移缺少自动化测试（P1）
`StarReadDatabase` 已有 v1→v6 完整链与全部 schema JSON（`app/schemas/.../1..6.json`），加 Room MigrationTestHelper 覆盖 v1/v3/v5→v6 的成本很低，收益明确，完全认可。

### 12. EPUB 目录同名文件误匹配（P1）
`resolveChapterSrc()` 只拿尾文件名做 `endsWith("/$tail")` 模糊匹配，`Text/chapter1.xhtml` 与 `Appendix/chapter1.xhtml` 会互相命中。应先以 NCX/nav 文档所在目录为基准解析相对 href、去 fragment、归一化路径，再与 `urlToSpine` 精确匹配，失败才回退尾段匹配。补充：`parseNcx` / `parseNavXhtml` 目前连目录文件所在目录都没传进去，改造时要一并补参数。

### 13. EPUB 图片缓存旧文件残留（P0/P1）
`uriStableName(uri)` 只由 URI 字符串生成目录名，`hasImage()` 命中 `img_$idx.` 前缀就跳过解压；同一 URI 下原 EPUB 被替换时确实可能读到旧图。用 `size + lastModified`（或内容哈希）作缓存版本、变化时清空目录重解即可。**触发范围比报告窄**：SAF 文档被整文件替换时 document id 通常也变，最典型的同 URI 原地覆盖来自 `file://` 路径；仍值得低成本防护。

### 17. `cleanupScope` 生命周期不清（P1）
`CoroutineScope(Dispatchers.IO)` 游离于 ViewModel 生命周期之外，`onCleared()` 里 fire-and-forget 且无异常处理；进程紧接着结束仍可能丢写。更可靠的做法是「重要跳转/退页时由调用方 await 显式保存」，把最终保存下沉到有明确所有权的 Repository，而不是依赖 `onCleared()` 兜底。

---

## 三、不认可 / 需调整的部分（逐条）

### 6. 「分页计算仍然可能阻塞主线程」——建议方案不认可
- **认可的部分**：`ensurePlan()`（`:422-462`）在 Main 同步执行，`MAX_MEASURED_CHARS = 250_000` 内走真实测量，字号滑块连续拖动时每帧都会 `plans.clear()` + `jumpTo(anchor)` 触发整章重测，存在真实卡顿风险。
- **不认可的部分**：`MAX_MEASURED_CHARS = 250_000` 并非随意写大，代码注释 `:286-294` 记录了 2026-12-25 的页底切字事故与实测数据（~1ms/页、25 万字约 400 页），是有意标定；不能仅凭「25 万不小」判为缺陷。报告提出的「后台准备分页 + generation ID + 旧布局作废」针对的是**当前尚不存在的异步分页任务**——现在所有 `ensurePlan` 都是同步的，没有旧异步结果覆盖新结果的问题，提前上 generation ID 是过度设计。合理顺序是先实测字号拖动时单章重测耗时，确有掉帧再做异步化与代际校验。

### 9. 「书籍删除不是原子流程」——事实认可，方案与优先级不认可
- **认可的部分**：`HomeViewModel.kt:223-246` 先删封面/缓存/incoming 文件、再 `bookDao.deleteByIds`，磁盘与 DB 不在同一事务；DB 删除失败会留下「书还在、封面和缓存已没」。
- **不认可的部分**：「标记待删除 → 清理文件 → 删行 → 下次启动扫描未完成删除任务」对单机离线个人阅读器过重。更简单且足够：先删 DB 行（外键 CASCADE 清理子表），再 best-effort 清理文件并记录日志；即使清理失败只是留下孤立缓存文件，不影响正确性。不建议引入删除任务状态机。

### 10. 「SAF 文件重授权身份问题」——身份分层方案不认可
- **认可的部分**：`HomeViewModel.kt:170-176` 对 `takePersistableUriPermission()` 用 `runCatching` 吞异常后直接 `bookDao.reauthorize(...)` 标记有效；若某些 DocumentProvider 不支持持久授权，重启后授权即失效，探活成功 ≠ 持久授权成功。这一点应修：明确判断持久化结果（对不支持持久授权的 provider 给出提示或降级策略）。
- **不认可的部分**：「Document 身份 / 内容身份分层、导入或重授权时计算 SHA-256」性价比低。`toDedupKey() = lastPathSegment` 是刻意兼容单文件 picker（`document/<id>`）与文件夹扫描（`tree/<volume>/document/<id>`）的同一尾段 id（见 `:511-516` 注释），并非疏漏；对大书在重授权回调里做全文件哈希会显著拖慢交互。文件大小 + 修改时间作为辅助即可，不必上完整哈希。

### 14. 「EPUB XHTML 文本解析是简化实现」——事实认可，不作为待修缺陷
- `SKIP_TAGS = setOf("script", "style", "head")`、XmlPullParser + `BLOCK_TAGS` 补换行，确实不处理 CSS 隐藏内容、ruby、SVG、复杂表格等。
- 但 `EpubParser.kt:9-16` 文件头已明确声明「EPUB 最小子集解析」「不做：固定版式/复杂 CSS/JS/字体嵌入」，这是既定产品边界而非 bug。认可「建立真实 EPUB 样本回归库以防退化」，不认可把它列为待修风险项。

### 15. 「`ReaderViewModel` 职责过重 / 拆成 7 个组件」——诊断认可，重构方案不认可
- 认可 647 行、同时承担内容加载/目录/分页/进度/书签/搜索/排版切换/计时/线控的诊断，也认可「不要继续往里堆功能」。
- **不认可现在拆成 7 个组件**：单屏幕个人阅读器引入 `BookContentRepository` / `PaginationCoordinator` / `ReadingProgressRepository` / `BookmarkRepository` / `BookSearchEngine` / `ReadingSessionTracker` 等一整套 DI 组件，样板成本大于收益，且当前没有多调用方复用需求。若要拆，优先只抽「分页协调」或「进度保存」其中一个即可。
- **报告低估了现有模块边界**：「分页系统应该独立于 Compose」在**算法层已经实现**——`:pagination` 是纯 JVM 模块，`PagePlanner` 依赖 `TextMeasurer` 接口，Compose 侧由 `ComposeTextMeasurer` 适配；ViewModel 中持有的是分页计划缓存、失效与锚点**协调逻辑**，不是算法本身。报告把它描述成尚未解耦，不准确。

### 16. 「Pager 双向同步需要更多测试」——测试认可，generation ID 不认可
- `ReaderScreen.kt:309-357` 确为 `LaunchedEffect(state.chapterIndex, state.pageIndex) → scrollToPage` 与 `snapshotFlow { settledPage } → onPageSelected` 双向同步，刻意避开 `currentPage` 回写竞态，思路正确。列出的 6 个交互场景值得补测试（滑动中跳目录、滑动中改字号、页数缩小后页码越界、旋转恢复、连点目录、搜索跳转叠加分页重建）。
- **不认可为当前实现加 generation ID**：理由同第 6 条——分页计划是同步生成并写入 `plans` 的，不存在异步布局结果需要代际丢弃；等真的异步化再加不迟。

### 附：§七 测试体系评价中的两处偏差
- 报告列出的边界测试建议中，**UTF-8 / UTF-16LE / UTF-16BE BOM、空流、空章节、全空白折叠、超长行/请求行**等已有单测覆盖（`CharsetDetectorTest`、`CharsetDetectorStreamingCharsetTest`、`StreamingTextDecoderTest`、`PagePlannerTest`、`ReaderPositioningTest`、`EpubSqueezeTest`、`LanTransferServerTest`），并非全部待补；真正缺的是跨模块集成测试与 Room 迁移测试，这一判断成立。
- 报告称「当前执行环境无法连接 Gradle Distribution 下载服务器，测试没有真正启动」属其环境限制；本机 `./gradlew test` 可正常完成且全部通过，因此本报告结论应视为「静态审查 + 本机单测基线通过」，而非「存在已复现的运行期故障」。

---

## 四、建议的修订优先级（相对报告的调整）

| 优先级 | 项目 | 理由 |
|---|---|---|
| P0 | #1 事务化 + 修正 `onSmartFormatToggled` 顺序；#2 真正有界队列与拒绝时关 Socket；#3 统一口径的资源硬上限（含封面提取） | 直接关系数据一致性、资源耗尽 |
| P1 | #4 搜索缓存与任务取消；#5 排版切换 CPU 出主线程；#7 关键操作立即保存 + 串行落库；#8 备份限额与字段校验；#11 迁移测试；#12 EPUB 严格路径匹配；#13 图片缓存版本；#17 进度保存所有权 | 可靠性与可维护性，改动可控 |
| P2（择一，非全套） | #6 实测字号拖动重分页耗时后再决定是否异步化；#9 简化为先删 DB 后删文件；#10 仅修持久授权失败判定；#15 仅在继续迭代时抽单个协调器；#16 补交互测试；#14 建样本库 | 报告中的大重构方案当前收益不足 |

**总体立场**：不推倒重写、不引入 Clean Architecture 分层、不替换自研阅读引擎，与报告的最终判断一致；但先做 P0 的具体加固，再按实测数据决定 P2 是否需要架构拆分。
