# TTS Server 打包指南

本文档说明如何从源码打包 TTS Server 的正式版（release）APK。

## 一、打包环境要求

| 依赖 | 版本 | 说明 |
|------|------|------|
| JDK | 25 | 项目 `jvmToolchain(25)`；Gradle 9.9.4 直接运行在 JDK 25 上 |
| Android SDK | platform-36、build-tools 35.0.0、platform-tools | compileSdk=36 |
| Gradle | 9.9.4（wrapper 自动下载） | 已内置在 `gradle/wrapper/` |

## 二、一键打包（推荐）

项目根目录已提供打包脚本 `build-apk.sh`，它会**自动检测并下载缺失的 JDK / Android SDK / 依赖**（走国内镜像），然后一键打包。

```bash
# Linux / macOS
./build-apk.sh

# Windows（Git Bash / WSL）
bash build-apk.sh
```

脚本会：
1. 检测 JDK 25（`JAVA_HOME` 或常见 `/usr/lib/jvm` 路径）
2. 检测 Android SDK，缺失则自动下载 cmdline-tools + platform-tools + platform-36 + build-tools
3. 生成 `local.properties`（指向 SDK）
4. 执行 `./gradlew :app:assembleAppRelease`
5. 打包完成后打印 APK 路径

> 注：该脚本原为作者 CNB 云环境编写（会找 `依赖/` 目录里的离线安装包，本仓库已删除该目录），无离线包时走在线下载分支。

## 三、手动打包

### 1. 准备 JDK
- 需安装 JDK 17（或 21），设置 `JAVA_HOME`
  ```bash
  export JAVA_HOME=/path/to/jdk
  export PATH=$JAVA_HOME/bin:$PATH
  ```

### 2. 准备 Android SDK
设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`，并安装组件：
```bash
export ANDROID_SDK_ROOT=$HOME/Android/Sdk
sdkmanager "platform-tools" "platforms;android-35" "build-tools;34.0.0"
```

### 3. 创建 local.properties
```bash
# 项目根目录，指向你的 SDK
echo "sdk.dir=$ANDROID_SDK_ROOT" > local.properties
```
> 签名文件不随仓库提供，请使用自己的 keystore，签名配置写在 `local.properties`（见下文）。

### 4. 打包
```bash
./gradlew :app:assembleAppRelease
```

### 5. 产物位置
```
app/build/outputs/apk/app/release/TTS-Server-*.apk
```

## 四、依赖缺失时怎么处理

项目依赖（AndroidX、Ktor、Kotlin 等）由 Gradle 自动下载，`settings.gradle` 中已配置 google() / mavenCentral() / JitPack 官方仓库（优先），阿里云镜像兜底，克隆后直接构建即可。

如果下载依赖时遇到问题：

| 现象 | 处理方法 |
|------|----------|
| 依赖下载很慢 | 确认 `settings.gradle` 中有阿里云镜像兜底配置 |
| 某个库找不到（如 aboutlibraries） | 官方仓库已在列表中，确认网络可达 |
| Gradle wrapper 下载慢 | 可把 `gradle-wrapper.properties` 的 `distributionUrl` 改成国内镜像 |
| JDK toolchain(25) 找不到 | 安装 JDK 25，或在 `gradle.properties` 配置 `org.gradle.java.installations.paths` |

### 手动下载缺失组件（备选）
如果脚本自动下载失败，可手动执行：
```bash
# 下载 cmdline-tools
curl -fSL -o clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
# 安装组件
sdkmanager "platform-tools" "platforms;android-36" "build-tools;35.0.0"
```

## 五、签名说明

正式版 APK 需要自己的签名文件（keystore），签名配置从 `local.properties` 读取：

`app/build.gradle` 的 release 签名从 `local.properties` 读取：
```properties
KEYSTORE_FILE=/absolute/path/to/release.jks
STORE_PASSWORD=CHANGE_ME
KEY_ALIAS=ttsserver
KEY_PASSWORD=CHANGE_ME
```

> 请保留好自己的 keystore，以便后续升级能保持同一签名。

## 六、常见问题

**Q: 报错 `Array has more than one element` / 转发器打不开？**
A: 这是 release 混淆（R8）裁剪了 `com.github.jing332.server` 包导致。已通过在 `lib-server/consumer-rules.pro` 添加 `-keep class com.github.jing332.server.**` 修复，直接打包即可。

**Q: 快节奏播放参数在哪改？**
A: 设置 → 快节奏播放 → 弹窗里的「最小静音时长」输入框（范围 150~2000ms，默认 200ms）。其他参数（保留比例、最长保留时长）为固定值。

**Q: 打包出来的 APK 文件名带日期？**
A: 版本名 `v1.26.062507` 固定，文件名由 `releaseTime()` 生成（如 `TTS-Server-v1.26.062507.apk`），每次打包可能带不同时间后缀，但版本号固定为 1509。
