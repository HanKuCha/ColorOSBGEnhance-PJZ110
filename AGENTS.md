# AGENTS.md

本文件面向在 `ColorOSBGEnhance`（包名 `com.frostwork.bgenhance`）代码库中协作的 AI 代理与开发者，明确项目的架构边界、核心设计原则、实机踩坑约束、UI 规范与提交发布流程。修改代码前请先通读本文件。

---

## 1. 项目概览与技术栈

- **定位**：面向 ColorOS / OPlus 系统的 LSPosed 后台增强与精细化应用驻留模块。
- **语言与构建**：纯 **Java 17**（不引入 Kotlin），Android Gradle Plugin + Gradle Kotlin DSL（`app/build.gradle.kts`），`minSdk = 29`、`targetSdk = 34`、`compileSdk = 37`。
- **Xposed 接口**：基于 `io.github.libxposed:api`（`minApiVersion = 101`、`targetApiVersion = 102`、`staticScope = true`、`autoHotReload = true`、`exceptionMode = protective`）。
- **单作用域架构（2.0+）**：`app/src/main/resources/META-INF/xposed/scope.list` 仅声明 `system`（系统框架 `android` / `system_server`）。
  - `com.oplus.athena` 的实际清理执行器运行在 `system_server` 内的 `OplusAthenaSystemService` 中（独立 `com.oplus.athena` 进程仅处理回调、Pinner 与统计），模块通过 `system_server` 双 ClassLoader 挂载并热重载 Athena Hook。
  - **禁止退回双作用域**要求用户单独勾选 Athena。
- **核心目录**：
  - `com.frostwork.bgenhance`：模块入口（`MainHook`）、Hook 注册与热重载（`FeatureRegistry`、`HookUtils`）、配置同步（`HookConfig`、`RemoteConfigMirror`）、诊断发送（`HookDiagnostics`、`ModuleBridgeProvider`）。
  - `com.frostwork.bgenhance.hooks`：各系统子系统 Hook（Athena、OSense、OGuard、HANS 冻结/快冻/定时/豁免/资源/唤醒/回冻/主动恢复、Alarm、AOSP `CachedAppOptimizerHook`、诊断桥启动保护）。
  - `com.frostwork.bgenhance.residency`：驻留策略模型、决策引擎（`ResidencyDecisionEngine`）与运行时身份索引（`ResidencyIdentityIndex`）。
  - `com.frostwork.bgenhance.diagnostics`：事件归一化、wire v3 编解码、有界 SQLite 存储与脱敏导出。
  - `com.frostwork.bgenhance.ui`：原生 Android View + Material 3 界面、ViewModel 与纯 Java `UiMapper`。
  - `app/src/test/java`：JUnit 4 + Robolectric 单元测试与厂商固件反射桩类。

### 常用命令

```bash
# 运行全量单元测试
./gradlew :app:testDebugUnitTest

# 运行指定测试类
./gradlew :app:testDebugUnitTest --tests "com.frostwork.bgenhance.hooks.HansRefreezeHookTest"

# 构建 Release APK（开启 R8 混淆与资源压缩）
./gradlew :app:assembleRelease
```

---

## 2. 核心设计原则（不可违背）

1. **Fail-Open 优先（宁可放行，不可破坏系统）**
   - 当配置不可用、身份未解析、UID/包名冲突、目标签名不匹配、反射异常或诊断出错时，**必须直接放行原系统行为**，禁止猜测身份或使用未经验证的宽松匹配强行拦截。
2. **保留内存与合理冻结，不破坏内核兜底**
   - 模块目标是减少系统过早结束后台并允许用户按需控制冻结/唤醒，而不是让所有应用常驻耗电。
   - 不拦截 LMKD / 内核极端内存回收、用户主动强停、应用崩溃与自行退出。
3. **严格的身份核验与多用户（应用分身）隔离**
   - 驻留规则按 `(packageName, userId)` 独立管理，运行时核验完整 `uid`（支持主用户 `0` 与分身用户如 `999`）。
   - 隔离进程 UID（`appId` `90_000..99_999`）必须正确映射到同用户宿主 UID 后判定，不可与普通应用混淆或误伤。
   - **核心系统 UID（`uid < 0 || (uid % 100_000) < 10_000`）、共享 `sharedUserId`、持续运行组件与模块自身（`com.frostwork.bgenhance`）严禁被拦截或开放危险配置**；高频 Hook 入口应提前跳过核心 UID，避免产生无效 `SYSTEM_UID` 噪声。
4. **跨版本 ROM 能力驱动，绝不误报**
   - 明确区分**“其他 ROM 版本独有特性”**与**“当前 ROM 存在但接口不兼容”**：
     - 仅存在于其他 ColorOS 版本的特性（例如 ColorOS 17 独有的 `athena_ai_battery_clear`，或缺少 AOSP Freezer 类的 ROM）必须返回 `HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT`（`NOT_APPLICABLE:ROM_FEATURE_ABSENT`），UI 与诊断页自动隐藏，**严禁弹出警告误导用户**。
     - 当前系统存在但签名变更或加载失败时，返回 `UNSUPPORTED_*` / `FAILED_FAIL_OPEN:*` 并安全 fail-open。
   - 新增或修改任何系统 Hook 前，必须基于真实 ROM 字节码（`oplus-services.jar`、`services.jar`、`Athena.apk` 等）核对类、方法签名、字段类型与调用链，并在对应的 `*Runtime` / `*Adapter` 中做精确校验。

---

## 3. Hook 开发、热重载与实机约束

1. **锁路径零阻塞原则（Locked-Path Discipline）**
   - AMS、HANS、OSense、OGuard、Alarm、CachedAppOptimizer 等回调通常在持有系统核心锁时执行：
     - **严禁**在 Hook 回调内执行 Binder IPC、磁盘 I/O、`PackageManager` 查询、阻塞等待或无界分配；
     - 所有反射 `Field` / `Method` 必须在 `install(ClassLoader)` 阶段预解析并缓存；
     - 诊断记录统一通过 `*FromLockedPath` 接口写入有界内存队列，由后台工作线程批量异步上报。
2. **LSPosed API 102 热重载与干净卸载**
   - 每个 `FeatureHook` 必须具备 `volatile boolean active` 守卫，并实现 `shutdown()`（必要时实现 `awaitShutdown(long)`）：置 `active = false`、注销状态监听器、停止自有线程/定时器、安全排空暂存状态（如回放已延迟的 Alarm）。
   - 所有 Hook 句柄必须经 `HookUtils` 跟踪管理，确保热重载时 `oldHandles` 全部精确替换或卸载，零句柄泄漏、零孤儿线程。
3. **ART 内联反优化（Deoptimization）**
   - Hook `private` 方法或被热路径直接调用的方法（例如 `OplusOsenseKillAction.killOneProcessLocked`、Athena 终端、`HansFastFreeze`、`HansAppStateMachine$FrozenState.transToMiddle`）时，必须对已知调用方执行 `HookUtils.deoptimize(...)`，防止 `speed-profile` / `bg-dexopt-job` 内联导致 Hook 失效。
4. **必须牢记的系统实机行为**
   - **HANS 状态机是层次结构**：在 ColorOS 16 / 17 的 `HansAppStateMachine` 中，状态层级为 `Default <- Running <- Middle <- Frozen`（`addState(mFrozenState, mMiddleState)`）。
     - `Frozen -> Middle` 只会调用 `FrozenState.exit()`，**不会**重新进入 `MiddleState.enter()`；
     - `Middle -> Frozen` 只会调用 `FrozenState.enter()`，**不会**调用 `MiddleState.exit()`。
     - 涉及状态机生命周期的 Hook 和单元测试必须遵循真实层次转移顺序，禁止仅用扁平状态机假定。
   - **Alarm 必须门控冻结态**：`AlarmWakeHook` 仅在目标 UID 当前处于 HANS 冻结态（`HansSceneManager.isFrozen(uid)` 等）时才执行唤醒策略，严禁拦截未冻结应用的正常闹钟。
   - **紧急/安全唤醒保护**：`ACTIVITY_INPUT`、`SYSTEM_SCENE`、同步 Binder 等安全唤醒源必须保持放行，避免解冻卡顿或系统死锁。
   - **配置同步双通道**：由于部分 libxposed API 101/102 实现在 `system_server` 中可能丢失 `RemotePreferences` 动态回调，配置写入须同步维护 `RemoteConfigMirror`（带版本号与 SHA-256 校验），读取端采用低开销空闲退避轮询，并在观察到框架正常推送时自动停轮询。
   - **诊断桥启动保护**：模块自身 `ModuleBridgeProvider` 依赖 `DiagnosticsBridgeStartupHook`（覆盖 `OplusAppStartupManager` 与 `ContentProviderHelperExtImpl`），确保系统服务可稳定拉起诊断 Provider。

---

## 4. 诊断存储与隐私约束

- 诊断传输使用 `wire v3`、单调序列号、epoch 截断（清除记录后丢弃旧队列）与有界 SQLite 存储（默认保留约 14 天 / 4096 条 / 12 MiB，支持 `incremental_vacuum` 与存储压力清理）。
- `hook_states` 区分 `install_error` 与 `runtime_error`（查询使用投影计算最终错误），UI 严格按当前 `boot_id` 与有效目录项过滤，不展示跨开机或已退役 Hook 的陈旧行。
- **隐私红线**：
  - 默认“复制诊断信息”必须脱敏（不含包名、UID、进程/开机标识与自由文本）；
  - 完整文件导出必须经用户明确确认并采用 `.partial` 校验原子写入；
  - 排查报告、文档、提交说明与回复中**严禁泄露测试机上的个人第三方应用名称或包名**。

---

## 5. UI / UX 设计规范

- **技术路线**：原生 Android View + Material 3（XML + ViewModel + 纯 Java `UiMapper`），不引入 Jetpack Compose。
- **主题与视觉一致性**：
  - 通过 Material You `DynamicColors` 跟随系统 / ColorOS 壁纸动态取色，开关、分段按钮、下拉选择器与强调色保持主色统一；
  - 同一页面或同级别选项保持统一控件风格，避免混搭芯片组、轮廓框与填充框。
- **零闪烁与零布局跳动**：
  - 首页与功能页不得出现“已运行 → 检查中 → 已运行”式的首帧状态回退闪烁；
  - 操作开关时不得在顶部插入瞬态提示横幅把页面内容顶下去再回弹（使用无位移反馈或 `Snackbar`）；
  - 策略详情页使用底部固定操作栏与未保存退出确认；快捷预设优先使用单行紧凑填充下拉（`CenteredDropdownTextView`），避免多行折行或窄屏截断。
- **Edge-to-Edge 布局安全**：
  - `UiUtils.applyEdgeToEdge` 会向顶部栏追加状态栏 `top` padding，因此所有顶部容器与 `MaterialToolbar` **必须使用 `android:layout_height="wrap_content"` + `android:minHeight="?attr/actionBarSize"`**，**严禁固定 `56dp`**（否则 padding 会将内容区压扁）；
  - 调整布局后须覆盖高 DPI / 大字号检查与布局测试。
- **中文文案**：面向普通用户、简洁克制，不暴露内部类名或枚举名，避免重复单位（如标题已含秒时输入框提示不重复写“（秒）”）。

---

## 6. 测试、混淆与安全规范

- **测试先行与回归覆盖**：
  - 每个缺陷修复与新特性必须补充针对性单元测试，覆盖真实运行路径与边界条件（如层次状态机转移、多用户 UID、fail-open、热重载 `shutdown()`）；
  - 提交前必须保证 `./gradlew :app:testDebugUnitTest` 全部通过。
- **R8 / ProGuard 校验**：
  - 新增 Hook、Manifest 组件或通过反射访问框架/Material 内部成员时，同步更新 `app/proguard-rules.pro` 并验证 `./gradlew :app:assembleRelease`。
- **签名与机密安全**：
  - **严禁**将 `.p12` / `.jks` 签名文件、密码文件（`.keystore-pass` / `.key-pass`）或任何令牌提交到 Git；
  - **严禁**在命令行输出、日志或对话中打印任何密码、私钥或 Token。
- **实机验证原则**：
  - 对测试设备进行状态检查时默认**只读**，不得修改用户已有的 `settings.xml` 与驻留规则；
  - 临时安装或抓包完成后及时清理 `/data/local/tmp` 下的临时文件。

---

## 7. Git 提交与版本发布规范

- **最小化原子提交**：每次提交只包含一个独立、完整、可验证的变更单元，禁止将无关修改打包提交。
- **提交信息风格**：遵循 Conventional Commits，使用简洁英文标题：
  - `feat(<scope>): ...` / `fix(<scope>): ...` / `style(<scope>): ...` / `docs: ...` / `test(<scope>): ...` / `chore: prepare <versionName>`
  - 复杂修复在正文中简明交代根因、影响面与修复方案。
- **版本提交与 Release 规范**：
  - 提升版本号的提交（`chore: prepare <versionName>`，仅更新 `app/build.gradle.kts` 中的 `versionCode` 和 `versionName`）必须放在该版本所有功能、修复与文档提交的**最后**；
  - Git Tag 与 GitHub Release 标题使用**不带 `v` 前缀**的版本号（例如 `2.0.0`，与 `1.4.2`、`1.4.0` 保持一致）；
  - 正式发布的签名 APK 必须在最终 Tag 提交确定后再执行 `:app:assembleRelease` 并签名，使 APK 内嵌的 Git 版本信息与 Tag 提交一致，文件名遵循：
    `ColorOSBgEnhance-<versionName>-vc<versionCode>-<shortSha>-signed.apk`。
