# WCX v350 补丁包（com.wcx.rewardfix）

本目录是在不重编整个 WCX Gradle 工程的前提下，对 `WCX_v350.apk`（`com.Johnny.wcx` v350）做的** dex 注入式补丁**源码与构建脚本。三个 Java 助手编译为一个 `classes5.dex`，注入 APK 后由原 `SkipRewardedAds` 功能的 `onEnable()` 调用 `RewardAdFix.install()` 启动。

修复的三个问题与真机验证状态见 **[`修复说明.md`](./修复说明.md)**。

## 目录结构

```
patch/
├── README.md                 # 本文件
├── 修复说明.md               # 三个修复的现象/根因/方案/验证状态
├── build_patch.sh            # 可复现构建：javac → d8 → 替换 classes5.dex → zipalign → apksigner
├── ENTRY_INJECTION.md        # 从原始 WCX_v350.apk 注入 install() 入口的 smali 说明
└── src/com/wcx/rewardfix/
    ├── RewardAdFix.java      # 小程序激励广告静默跳过 + 发奖状态机；install() 总入口
    ├── CallMediaUnlock.java  # 视频通话中解锁聊天语音/视频消息播放（v18）
    └── AutoOriginalFix.java  # 聊天「自动查看原图」打开即点（v21）
```

## 工作原理（注入路线）

1. `RewardAdFix.install()` 是总入口：
   - `hookBridge(hostCl)`：拦截小程序激励广告桥接（v14 静默方案）。
   - `CallMediaUnlock.install(hostCl)`：视频通话媒体解锁（v18）。
   - `AutoOriginalFix.install(hostCl)`：自动查看原图（v21）。
2. 三个助手都通过 Xposed API（`de.robv.android.xposed`）hook 微信进程，运行在 WCX 模块进程内；不依赖重编 WCX 主工程。
3. 入口调用点：在原 APK 的 `classes2.dex` 中 `com/Johnny/wcx/features/items/miniapps/SkipRewardedAds.smali` 的 `onEnable()` 内插入一行：
   ```smali
   invoke-static {}, Lcom/wcx/rewardfix/RewardAdFix;->install()V
   ```
   已完成入口注入的基线包（v14 及之后）无需再改 smali，后续迭代只需替换 `classes5.dex`。

## 快速构建（在 Linux + JDK21 + Android SDK 环境）

```bash
# 1) 准备：JDK21、android-37 android.jar、build-tools(含 d8/zipalign/apksigner)、
#    Xposed API 82 jar、签名 keystore、已注入入口的基线 APK（如 v14/v18/v21 补丁包）
# 2) 编辑 build_patch.sh 顶部变量（路径、基线 APK、keystore、输出名）
# 3) 执行
bash patch/build_patch.sh
```

脚本流程：`javac -source 8 -target 8` → `d8 --min-api 26` → 用 Python zipfile 把 `classes5.dex` 替换进基线 APK（保留压缩方式/属性）→ `zipalign -p 4` → `apksigner sign`。

> 签名证书必须与已安装补丁包一致（本系列使用 `build/wcx-fixed.jks`，alias `wcxfix`），才能 `adb install -r` 覆盖安装；更换证书会被 Android 视为新应用，需先卸载旧包（会丢失 WCX 配置）。

## 并入 WCX Gradle 主工程（可选的原生集成路线）

若希望从源码完整构建 WCX：

1. 把 `patch/src/com/wcx/rewardfix/` 整个目录复制到
   `app/src/main/java/com/wcx/rewardfix/`（包名保持 `com.wcx.rewardfix`）。
2. 在模块加载入口（`app/src/standard/java/com/Johnny/wcx/loader/entry/lxp/LxpHookImpl.kt`
   或传统入口 `Xp51HookEntry`）的 `handleLoadPackage` / 模块初始化处，对 `com.tencent.mm`
   进程调用 `RewardAdFix.install()`（需先拿到微信 ClassLoader，可由 `AndroidAppHelper.currentApplication().getClassLoader()` 获取）。
3. 确保 `app` 模块依赖 Xposed API（`de.robv.android.xposed:api:82`，原工程 `libs/` 下已有 `xposed-api-82.jar` 时直接 `implementation files(...)`）。
4. 按原工程 Gradle 流程构建 `standard`/`legacy` 两个 flavor 的 APK。

> 注意：原生集成后，`RewardAdFix` 内 `hookActivity/hookDialog/hookClassLoader` 等 appbrand 进程窗口 hook 仍按进程名判断，行为与注入路线一致；但完整 Gradle 构建需要 Android SDK、NDK/Rust（工程含 `Cargo.toml`、`app/src/main/rust`）等依赖，环境要求更高。

## 应用内「检查更新」通道

`app/src/main/java/com/Johnny/wcx/constants/RepoConfig.kt` 集中配置本修复版 GitHub 仓库：

```kotlin
const val OWNER_REPO = "YOUR_GITHUB_USER/wcx-fixed"   // 上传前替换为 真实用户名/仓库名
```

`AppUpdater` 与更新失败兜底链接均读取该配置。发布 Release 时建议使用 tag `v350.1`（或 `350.1`），
`AppUpdater.extractVersionCode` 会把 `350.1` 编码为 `3500100`，与 `app/build.gradle.kts` 的
`versionCode = 3500100` 对齐；同版本不提示更新，更高版本（如 `350.2`）可正常提示。

## 真机验证与日志 tag

- 激励广告：`RewardAdFix`（log tag 见源码 `log()`，历史为 `WCX` / `RewardAdFix`）。
- 通话解锁：`WCXCallMedia`。
- 自动查看原图：`WCXAutoOrig`。

抓取示例：

```bash
adb logcat -v time -s WCXAutoOrig:I WCXCallMedia:I WCX:I
```

## 免责声明

本补丁仅用于学习与个人设备上的功能修复，微信及相关商标归腾讯所有；请遵守对应软件用户协议与法律法规，风险自负。
