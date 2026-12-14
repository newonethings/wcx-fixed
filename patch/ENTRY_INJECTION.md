# 从原始 WCX_v350.apk 首次注入补丁入口

`build_patch.sh` 默认基于「已注入入口」的补丁基线包（v14 及之后），只替换 `classes5.dex`。
若要从**未经修改的原始 `WCX_v350.apk`** 完整复现，需要先把 `RewardAdFix.install()` 调用
插入到 WCX 自身的 `SkipRewardedAds` 功能 `onEnable()` 中，否则 `classes5.dex` 不会被加载执行。

## 背景

- 功能源码：`app/src/main/java/com/Johnny/wcx/features/items/miniapps/SkipRewardedAds.kt`
- 编译后位于 APK 的 `classes2.dex`，smali 路径：
  `com/Johnny/wcx/features/items/miniapps/SkipRewardedAds.smali`
- 真机 8.0.80 / v350 中，`onEnable()V` 内已有功能初始化逻辑；在该方法体开头（或任意
  保证执行一次的位置）插入静态调用即可。

## 步骤（使用 baksmali / smali，需 JDK21）

```bash
# 1) 解包原始 APK（只反编译 classes2.dex 即可，也可整包 baksmali）
mkdir -p work && cd work
unzip -o /path/to/WCX_v350.apk classes2.dex
java -cp "<smali-baksmali jar 及依赖>" com.android.tools.smali.baksmali.Main \
  disassemble classes2.dex -o smali2

# 2) 定位 onEnable
grep -n "\.method.*onEnable" smali2/com/Johnny/wcx/features/items/miniapps/SkipRewardedAds.smali
#    找到形如：.method public final onEnable()V

# 3) 在 onEnable() 方法体的第一条指令前插入（注意寄存器：静态调用无需参数/返回值）：
#    invoke-static {}, Lcom/wcx/rewardfix/RewardAdFix;->install()V
#
#    示例（在 .registers / 第一条指令之后插入）：
#      .method public final onEnable()V
#          .registers N
#          invoke-static {}, Lcom/wcx/rewardfix/RewardAdFix;->install()V
#          ... 原有指令 ...
#      .end method

# 4) 回编 classes2.dex
java -cp "<smali jar 及依赖>" com.android.tools.smali.smali.Main \
  assemble smali2 -o classes2-new.dex

# 5) 用新 classes2.dex 替换 APK 内同名条目，并加入补丁 classes5.dex
#    （可用 Python zipfile 保留压缩方式；classes5.dex 由 build_patch.sh 产出）
#    然后 zipalign -f -p 4、apksigner sign（与 build_patch.sh 相同签名）。
```

## 注意事项

1. **只插入一次**：`RewardAdFix.install()` 内部用 `AtomicBoolean INSTALLED` 去重，重复调用安全，
   但仍建议只在 `onEnable()` 插入一次，避免无谓开销。
2. **签名一致性**：补丁包需使用与已安装版本相同的 keystore 签名才能 `adb install -r` 覆盖安装。
   本系列历史构建使用自签名 keystore（alias `wcxfix`，证书 SHA-256
   `f9ff898ca808c07f4aa72a9c3e04256c0d1ebee7d3a8ebff05b55e9f3eb6d64e`）；
   keystore 文件与口令属于私有构建凭据，**不要提交到公开仓库**，请通过环境变量 `KEYSTORE/KEY_ALIAS/KEY_PASS`
   传入（见 `build_patch.sh`）。更换签名会导致无法覆盖安装，需先卸载旧版（WCX 配置会丢失）。
3. **多 dex**：原始 v350 含 `classes.dex` ~ `classes4.dex`；补丁助手放入新增的 `classes5.dex`，
   不要覆盖原有 dex。
4. **入口也可走原生集成**：若从 Gradle 源码完整构建，可改为在 `LxpHookImpl` 模块入口调用
   `RewardAdFix.install()`，无需 smali 注入，见 `README.md`「并入 WCX Gradle 主工程」。
5. 本仓库 `patch/src` 中的 Java 不参与原 Gradle 构建（位于 `patch/` 而非 `app/src/main/java`），
   因此直接 `./gradlew assembleStandardRelease` 不会编译它们；这是刻意的隔离，避免影响上游构建。
