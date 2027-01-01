# CloudRip

> 当前版本：**1.0.1**（versionCode 12）

CloudRip 是一个 Android 原生网盘分享链接解析与多线程下载工具（包名 `marin.cloudrip`），使用 Kotlin + Jetpack Compose（Material 3 Expressive）独立实现。

## 功能

- **网盘分享解析**：夸克网盘、UC 网盘、迅雷云盘、百度网盘、123 云盘、139 云盘、115 网盘、光雅、蓝奏云（支持提取码自动识别、目录浏览、多选下载、中转/直链）
- **视频平台解析**：抖音、快手、哔哩哔哩、小红书
- **下载引擎**：HTTP Range 多线程分片 + 断点续传 + 自动重试 + 并发任务队列 + 百度 P2P 下载 + Gopeed 内核（在线获取或导入 AAR）
- **视频解析**：抖音 / 快手 / 哔哩哔哩 / 小红书无水印解析
- **多语言与主题**：简体中文 / English，Material 3 动态取色与深浅色主题
- **悬浮窗速析**：复制链接后悬浮球一键解析（需悬浮窗权限）
- **多 Agent 生态/公告**：GitHub 仓库公告（ANNOUNCEMENT.md，多源回退 + 本地缓存），设置页可手动查看
- **账号管理**：独立「账号」Tab，应用内 WebView 登录，Cookie / 凭证只保存在本机
- **下载通知**：前台服务（dataSync）常驻聚合进度通知，完成 / 失败单独提醒，通知栏可「暂停全部」
- **首次启动引导**：欢迎页 / 用户协议 / 权限准备（通知、后台运行、存储权限），流体渐变背景 + 弹性动画
- **GitHub 检查更新**：启动时自动检测 + 设置页手动检查，更新源仓库可在设置中修改（默认 `KitagawaMar1n/CloudRip`）

## 构建

需要 JDK 17 和 Android SDK（compileSdk 36），用 Android Studio 打开本仓库，或在本机 Gradle 8/9 下执行：

```bash
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` 中写入 `sdk.dir=<你的 Android SDK 路径>`（该文件不入库）。仓库包含完整源码及构建所需资源（`app/libs/gopeed-classes.jar`、`app/src/main/res/drawable-nodpi/support_qr.png`），克隆后可直接构建。

## 更新机制

本仓库的 [Releases](../../releases) 页面发布带 `.apk` 附件的 Release 后，已安装的 App 会在启动时自动提示新版本（比较 `tag_name` 与当前 `versionName`），也可以在「设置 → 更新」里手动检查。tag 使用 `vX.Y.Z` 格式。

## 免责声明

本项目仅提供本地解析与下载工具，不存储、不上传任何网盘文件；所有解析内容版权归原权利人所有，请仅用于个人学习与合法备份用途。第三方平台接口可能随时变化导致解析失效。功能设计参考了 YunX 等开源项目，界面与代码为独立实现。