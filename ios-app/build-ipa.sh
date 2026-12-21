#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if ! xcodebuild -version >/dev/null 2>&1; then
  echo "错误：本机尚未安装完整版 Xcode.app（当前仅为 CommandLineTools，缺少 iOS SDK）。"
  echo "请从 Mac App Store 安装 Xcode，然后执行："
  echo "  sudo xcode-select -s /Applications/Xcode.app/Contents/Developer"
  echo "  ./build-ipa.sh"
  echo ""
  echo "如果不想在本机装 12GB Xcode，可将项目推送到 GitHub，自动触发 .github/workflows/build-ios-ipa.yml 云端编译无签名 .ipa 后用 Sideloadly / AltStore 安装到 iPhone。"
  exit 1
fi

if [ ! -d "OmniLive.xcodeproj" ]; then
  if command -v xcodegen >/dev/null 2>&1; then
    xcodegen generate
  else
    echo "正在通过 Homebrew 安装 xcodegen 以生成 Xcode 工程..."
    brew install xcodegen && xcodegen generate
  fi
fi

BUILD_DIR="./build"
rm -rf "$BUILD_DIR"

echo "==> 编译 iOS Release (.app)..."
xcodebuild \
  -project OmniLive.xcodeproj \
  -scheme OmniLive \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath "$BUILD_DIR/DerivedData" \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  build

APP_PATH="$BUILD_DIR/DerivedData/Build/Products/Release-iphoneos/OmniLive.app"
mkdir -p "$BUILD_DIR/Payload"
cp -R "$APP_PATH" "$BUILD_DIR/Payload/"
(cd "$BUILD_DIR" && zip -qr "../../OmniLive-ios-v1.0.2-unsigned.ipa" Payload)
ls -lh "../OmniLive-ios-v1.0.2-unsigned.ipa"
echo "==> 已生成 iOS 安装包：$(cd .. && pwd)/OmniLive-ios-v1.0.2-unsigned.ipa"
echo "提示：可使用 Sideloadly / AltStore / 爱思助手 自签名安装到 iPhone，或在 Xcode 中选择你的 Apple ID 直接真机运行。"
