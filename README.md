# 流量助手 (TrafficRunner)

一个轻量级安卓流量消耗工具（流式读取测速数据并直接丢弃，**不写入本地存储**、不占手机空间）。

## 核心功能

- **仅移动网络运行（防误耗 Wi-Fi）**：默认开启，检测到连接 Wi-Fi 或无网络时自动暂停，切回 4G/5G 自动恢复，并通过 `Network.openConnection()` 绑定蜂窝网络。
- **流量上限自动停止**：支持 `1 GB` / `5 GB` / `10 GB` / `50 GB` / `不限制`，达到目标后自动停止并通知提醒。
- **后台保活**：采用前台服务（Foreground Service `dataSync`）配合通知栏实时显示已用流量与速率，防止切到后台被系统中断。
- **限速与并发控制**：支持 1~8 线程调节，以及 `0~50 MB/s` 总速率上限，减少手机发热与耗电。

## 如何获取 APK 安装包

### 方式一：通过 GitHub Actions 云端自动打包（推荐，无需本地环境）

1. 在 GitHub 上新建一个仓库（公开或私有均可）。
2. 将本项目推送到 GitHub：
   ```bash
   cd /Users/xlfb/Downloads/TrafficRunner
   git init
   git add .
   git commit -m "init TrafficRunner"
   git branch -M main
   git remote add origin <你的仓库地址>
   git push -u origin main
   ```
3. 打开 GitHub 仓库页面的 **Actions** 标签页，等待 `Build Android APK` 运行完成（约 1~2 分钟）。
4. 点击该次运行记录，在底部的 **Artifacts** 中下载 `TrafficRunner-debug-apk`，解压即可得到 `app-debug.apk` 并安装到安卓手机。

### 方式二：使用 Android Studio 本地编译

1. 用 Android Studio 打开 `/Users/xlfb/Downloads/TrafficRunner`。
2. 等待 Gradle 同步完成。
3. 点击菜单 **Build -> Build Bundle(s) / APK(s) -> Build APK(s)** 即可生成安装包。
