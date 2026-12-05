# Blink Android

**Blink Android** 是 [Creeper-OF/Blink](https://github.com/Creeper-OF/Blink) 生态的纯原生安卓客户端，采用 Kotlin + Jetpack Compose + Material 3 构建，定位为简洁轻快的本地文件管理器与 Windows 端 Blink 局域网/远端无缝互连伴侣。

## Phase 1 核心能力

- **本地文件管理**：支持 Android 11+ 完整本地文件管理权限（`MANAGE_EXTERNAL_STORAGE`）、分类快捷入口（图片/视频/音频/文档/压缩包/安装包/下载）、列表/网格视图切换、图片与视频缩略图、新建文件夹、复制、移动、重命名、删除、ZIP 压缩与解压。
- **局域网一键发现电脑端 Blink**：原生对接 Windows 端 UDP `52441` 发现协议（`BLINK_DISCOVER_V1` / `BLINK_PEER_V1`），免输 IP 自动发现同一局域网下的电脑端 Blink，同时支持手动添加设备。
- **电脑共享目录互传与在线播放**：原生对接 Windows 端 `52440` 端口 WebDAV/HTTP（支持 Basic Auth 密码认证与只读共享提示），支持浏览目录、双向文件上传/下载（带前台通知与实时进度）、新建/删除目录，以及基于 HTTP Range 分段流式读取的图片直看与音视频在线播放。

## 构建与测试

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug assembleRelease
```

## 开源协议

Apache-2.0
