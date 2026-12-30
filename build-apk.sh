#!/usr/bin/env bash
# =============================================================================
#  TTS Server 一键打包脚本（正式版 release APK）
#
#  功能：
#   1. 准备 JDK（优先使用项目 依赖/ 文件夹里的安装包，其次已装 JDK，最后联网下载）
#   2. 准备 Android SDK（优先使用 依赖/ 里的 zip 安装包离线安装，其次 sdkmanager 在线）
#   3. 生成 local.properties（指向 SDK，配置公共签名 release.jks）
#   4. 执行 :app:assembleAppRelease 生成正式版 APK
#
#  用法：
#   ./build-apk.sh
#
#  可选环境变量：
#   ANDROID_SDK_ROOT : 指定 SDK 安装目录（默认 $HOME/Android/Sdk）
#   JAVA_HOME        : 指定 JDK 目录
# =============================================================================
set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$PROJECT_DIR"

# 依赖安装包目录（项目根目录的「依赖」文件夹）
DEPS_DIR="$PROJECT_DIR/依赖"

ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"

echo "======================================================================"
echo " TTS Server 正式版 APK 打包脚本"
echo "======================================================================"

# ---------------------------------------------------------------------------
# 1. 准备 JDK
#    项目 jvmToolchain(25)，这里准备 JDK 25 作为 Gradle / 编译运行环境
# ---------------------------------------------------------------------------
ensure_jdk() {
  if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    echo "[JDK] 使用已设置的 JAVA_HOME: $JAVA_HOME"
    return
  fi
  # 常见已装 JDK
  for d in /usr/lib/jvm/java-25-openjdk-amd64 \
           /usr/lib/jvm/java-25-openjdk \
           /usr/lib/jvm/java-21-openjdk-amd64 \
           /usr/lib/jvm/java-17-openjdk-amd64 \
           /usr/lib/jvm/java-17-openjdk \
           /opt/jdk17; do
    if [ -x "$d/bin/java" ]; then
      export JAVA_HOME="$d"
      echo "[JDK] 找到 JDK: $JAVA_HOME"
      return
    fi
  done
  echo "[JDK] 未找到已安装 JDK，尝试从项目 依赖/ 安装 openjdk-21 ..."
  if ls "$DEPS_DIR"/openjdk-21-*.deb 1>/dev/null 2>&1; then
    if [ "$(id -u)" -eq 0 ]; then
      dpkg -i "$DEPS_DIR"/openjdk-21-*.deb 2>/dev/null || true
      apt-get install -f -y 2>/dev/null || true
      export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
      echo "[JDK] 已从 依赖/ 安装 JDK21: $JAVA_HOME"
    else
      echo "[错误] 需要用 deb 安装 JDK，请用 root 运行，或先设置 JAVA_HOME"
      exit 1
    fi
  else
    echo "[错误] 未找到 JDK，请设置 JAVA_HOME 或先运行 依赖/setup_env.sh"
    exit 1
  fi
}

# ---------------------------------------------------------------------------
# 2. 准备 Android SDK（优先用 依赖/ 里的 zip 离线安装）
# ---------------------------------------------------------------------------
ensure_sdk() {
  mkdir -p "$ANDROID_SDK_ROOT"

  # 2.1 cmdline-tools
  local CMDTOOLS="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
  if [ ! -x "$CMDTOOLS" ]; then
    if [ -f "$DEPS_DIR/cmdline-tools.zip" ]; then
      echo "[SDK] 用 依赖/cmdline-tools.zip 离线安装 ..."
      mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
      unzip -q -o "$DEPS_DIR/cmdline-tools.zip" -d /tmp/clt_tmp
      if [ -d /tmp/clt_tmp/cmdline-tools ]; then
        mv -f /tmp/clt_tmp/cmdline-tools "$ANDROID_SDK_ROOT/cmdline-tools/latest"
      fi
      rm -rf /tmp/clt_tmp
    else
      echo "[SDK] 下载 commandlinetools ..."
      mkdir -p /tmp/clt_dl
      curl -fSL --retry 3 -o /tmp/clt_dl/clt.zip "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
      unzip -q -o /tmp/clt_dl/clt.zip -d /tmp/clt_dl/x
      mv -f /tmp/clt_dl/x/cmdline-tools "$ANDROID_SDK_ROOT/cmdline-tools/latest"
      rm -rf /tmp/clt_dl
    fi
  else
    echo "[SDK] cmdline-tools 已存在"
  fi

  # 2.2 SDK 组件（platform-tools / platforms;android-36 / build-tools;36.0.0）
  local NEED_PT=false; [ ! -f "$ANDROID_SDK_ROOT/platform-tools/adb" ] && NEED_PT=true
  local NEED_PL=false; [ ! -d "$ANDROID_SDK_ROOT/platforms/android-36" ] && NEED_PL=true
  local NEED_BT=false; [ ! -d "$ANDROID_SDK_ROOT/build-tools/36.0.0" ] && NEED_BT=true
  # AGP 默认还会用到 build-tools;35.0.0，缺失会导致 release 构建失败
  local NEED_BT35=false; [ ! -d "$ANDROID_SDK_ROOT/build-tools/35.0.0" ] && NEED_BT35=true

  if $NEED_PT || $NEED_PL || $NEED_BT; then
    echo "[SDK] 安装缺失的 SDK 组件（platform-tools / android-36 / build-tools 36.0.0）..."
    # 优先用 依赖/ 里的 zip
    if $NEED_PT && [ -f "$DEPS_DIR/platform-tools.zip" ]; then
      echo "  [离线] platform-tools"
      unzip -q -o "$DEPS_DIR/platform-tools.zip" -d "$ANDROID_SDK_ROOT"
    fi
    if $NEED_PL && [ -f "$DEPS_DIR/platform-36.zip" ]; then
      echo "  [离线] platforms;android-36"
      mkdir -p "$ANDROID_SDK_ROOT/platforms"
      unzip -q -o "$DEPS_DIR/platform-36.zip" -d "$ANDROID_SDK_ROOT/platforms"
    fi
    if $NEED_BT && [ -f "$DEPS_DIR/build-tools.zip" ]; then
      echo "  [离线] build-tools;36.0.0"
      mkdir -p "$ANDROID_SDK_ROOT/build-tools/36.0.0"
      unzip -q -o "$DEPS_DIR/build-tools.zip" -d "$ANDROID_SDK_ROOT/build-tools/36.0.0"
    fi
  else
    echo "[SDK] platform-tools / platform-36 / build-tools-36 已就绪"
  fi

  if $NEED_PT || $NEED_PL || $NEED_BT || $NEED_BT35; then
    if [ -x "$CMDTOOLS" ]; then
      echo "  [在线] 接受 SDK 许可证并补齐缺失组件（含 build-tools;35.0.0）"
      yes | "$CMDTOOLS" --sdk_root="$ANDROID_SDK_ROOT" --licenses > /dev/null 2>&1 || true
      local PKGS=""
      if $NEED_PT; then PKGS="$PKGS platform-tools"; fi
      if $NEED_PL; then PKGS="$PKGS platforms;android-36"; fi
      if $NEED_BT; then PKGS="$PKGS build-tools;36.0.0"; fi
      if $NEED_BT35; then PKGS="$PKGS build-tools;35.0.0"; fi
      if [ -n "$PKGS" ]; then
        yes | "$CMDTOOLS" --sdk_root="$ANDROID_SDK_ROOT" $PKGS > /dev/null 2>&1 || true
      fi
    fi
  fi
  echo "[SDK] SDK 就绪: $ANDROID_SDK_ROOT"
}

# ---------------------------------------------------------------------------
# 3. 生成 local.properties（SDK + 公共签名 release.jks）
# ---------------------------------------------------------------------------
write_local_properties() {
  local sig=""
  if [ -f "$PROJECT_DIR/release.jks" ]; then
    sig="
KEY_PATH=$PROJECT_DIR/release.jks
KEY_PASSWORD=CHANGE_ME
ALIAS_NAME=ttsserver
ALIAS_PASSWORD=CHANGE_ME"
  else
    echo "[签名] 未找到 release.jks，将使用 debug 签名"
  fi
  cat > "$PROJECT_DIR/local.properties" <<EOF
sdk.dir=$ANDROID_SDK_ROOT$sig
EOF
  echo "[配置] local.properties -> sdk.dir=$ANDROID_SDK_ROOT"
}

# ---------------------------------------------------------------------------
# 4. 执行打包
# ---------------------------------------------------------------------------
build() {
  echo "======================================================================"
  echo " 开始打包 :app:assembleAppRelease ..."
  echo "======================================================================"
  "$PROJECT_DIR/gradlew" :app:assembleAppRelease --console=plain --stacktrace
  local apk=$(find "$PROJECT_DIR/app/build/outputs/apk/app/release" -name "*.apk" | head -1)
  if [ -n "$apk" ]; then
    echo ""
    echo "======================================================================"
    echo " 打包成功！"
    echo " APK: $apk"
    echo "======================================================================"
  else
    echo "[错误] 未找到生成的 APK，打包可能失败。"
    exit 1
  fi
}

# 执行
ensure_jdk
export PATH="$JAVA_HOME/bin:$PATH"
echo "[JDK] 版本: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
ensure_sdk
write_local_properties
build
