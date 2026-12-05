# RoadLog · 行程轨迹

一款轻量级 Android GPS 出行记录工具，无需提前设置目的地，随时开始记录，结束后自动保存行程。

V1.13 更新为统一的黑金界面，采用全新应用图标、紧凑的仪表盘、金色轨迹和深色设置界面。

## 主要功能

- GPS 实时定位与行程轨迹记录
- 出行时间、总里程、最高速度、平均速度统计
- 地图展示，支持点击路线任意位置查看估算速度
- 支持步行、骑行、开车、公交、地铁及自定义出行方式
- 支持后台与锁屏定位记录
- 支持按测量时间保存延迟送达的 GPS 点。点开历史行程的采样间隔可查看断点时间和本地运行诊断
- 结束记录前二次确认，防止误触
- 历史行程查看、重命名及删除
- 本地数据导入与导出
- 支持 FTP、SMB 文件服务器备份与恢复

## 地图支持

支持 OpenStreetMap、高德地图及自定义地图源。高德地图需要配置对应的 SDK Key。

GPS 轨迹记录无需持续联网，地图加载依赖网络或本地缓存。

## 使用方法

1. 选择出行方式。
2. 点击开始记录。
3. 到达目的地后点击结束并保存，再点击确认结束；取消则继续记录。通知栏结束记录同样需要确认。
4. 在历史记录中查看路线与速度统计。

后台记录需授予相关定位和运行权限，实际定位效果受设备、系统及定位环境影响。

## 下载安装

支持 Android 8.0 及以上版本。

安装包发布地址：[Releases](https://github.com/EastSlavs/RoadLog/releases)

## 技术栈

- Java
- Android 原生开发
- SQLite
- Android LocationManager
- Gradle
- OpenStreetMap / 高德地图 SDK
- FTP / SMB

## 数据与隐私

行程数据默认保存在手机本地，无需自建服务端。用户可自行导出数据或备份到指定文件服务器。

## 源码构建

需要 JDK 17 和 Android SDK 35。

Windows：`gradlew.bat :app:assembleDebug`

Linux / macOS：`./gradlew :app:assembleDebug`

生成的 APK 位于 `app/build/outputs/apk/debug/`。
