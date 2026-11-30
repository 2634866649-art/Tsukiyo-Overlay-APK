# Tsukiyo Overlay APK

本仓库用于构建和分发月夜（Tsukiyo）悬浮字幕测试版 APK。

## 下载

构建成功后，请前往 [Releases 发布页](https://github.com/2634866649-art/Tsukiyo-Overlay-APK/releases) 下载 APK。

## 构建方式

GitHub Actions 会检出固定版本的上游项目 `Zyakusen/tsukiyo`，应用本仓库 `overlay/patches/` 中的少量悬浮字幕补丁，运行单元测试并构建 Debug APK，最后将 APK 发布为 Release 附件。

无需配置访问令牌。悬浮窗补丁层在本仓库公开；上游项目源码仍由原作者仓库维护，本仓库不复制完整上游源码。

## 安装说明

这是独立测试包，包名带有 `.overlaytest` 后缀，版本名带有 `-overlay-test`，设计为与官方 Tsukiyo 并存安装。首次使用悬浮字幕时，需要在 Android 系统设置中授予“显示在其他应用上层”权限。

## 许可

上游 Tsukiyo 项目采用其仓库声明的许可证。本仓库补丁按原开发项目的相应许可及上游项目要求使用。
