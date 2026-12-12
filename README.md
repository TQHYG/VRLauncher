# VRLauncher

基于 **Magisk / KernelSU / Shizuku / Sui + VirtualDisplay + Google Cardboard OSS SDK** 的纯端侧 Android VR 桌面启动器（面向现代 Android 14–16，支持一加 Ace 3V / ColorOS 16 等设备）。

## 核心特性

- **多提权方案统一支持**：内置 `IVrPrivilegedService` AIDL 特权服务，自动支持 **Magisk / KernelSU**（`libsu` `RootService`）与 **Shizuku / Sui**（Shell 或 Root 模式 `UserService`）。
- **真·多虚拟屏零拷贝渲染**：将每个第三方 App 启动到独立 `VirtualDisplay`（`ActivityOptions.setLaunchDisplayId` / `am start --display`），通过 Binder 零拷贝绑定到 OpenGL ES 3.0 `SurfaceTexture` 曲面巨幕。
- **Google Cardboard OSS SDK**：原生集成 `googlevr/cardboard`（v1.36.0）C++ 头部 3DoF 追踪、视角回正、双眼畸变矫正与二维码眼镜参数导入，并支持 16 KB 页大小对齐。
- **超限自动收纳与退出保活**：
  - 设置可调最大同时运行应用数量；超限时自动将最久未使用的面板收纳进 **已打开应用切换器** 并暂停渲染，点选即可恢复。
  - 仅在应用切换器里点击 **关闭回收** 时才释放虚拟屏并强制结束应用进程。
  - 退出 VRLauncher 时自动释放所有 `VirtualDisplay`，但不关闭其中的第三方应用（系统将其移回主屏以便在应用外继续使用）。
- **双入口设置**：长按桌面应用图标即可在普通 2D 屏幕进入设置，也可在 VR 空间内的设置面板动态调整（分辨率、DPI、Xbox A/B 键位、并发上限、滚动模式、视距/缩放/弧度、提权后端等）。
- **通知与控制中心**：长按 `Start` 唤出，支持实时系统通知读取/清除与 Wi-Fi / 蓝牙 / 音量 / 扫码 / 退出快捷控制。

## Xbox 蓝牙手柄键位

| 按键 | 功能 |
|---|---|
| `LB` / `RB` | 切换正前方聚焦的 VR 面板 |
| 左摇杆 | 移动当前聚焦面板上的虚拟鼠标指针 |
| `RT` | 点击 / 按住拖拽虚拟鼠标位置 |
| 十字键 | 在当前应用或面板内进行焦点导航 |
| 右摇杆 | 上下/左右滚动（支持模拟手指滑动或原生滚轮） |
| `RS`（按下右摇杆） | VR 视角回正 |
| `A` / `B` | 默认 `A 返回`、`B 确认`（可在设置中切换为 `A 确认`、`B 返回`） |
| `X` | 菜单 / 切换器 |
| `Select` | 所有面板全景概览模式 |
| `Start`（短按） | 返回应用列表主桌面 |
| `Start`（长按 ≥0.5s） | 唤出 / 隐藏通知与控制中心 |

## 构建方式

### 1. GitHub Actions 自动编译（推荐）
推送到 `main` 分支或手动触发 `Build VRLauncher APK` 工作流，CI 会自动编译 Google Cardboard OSS SDK v1.36.0 与 `VRLauncher-debug.apk` / `VRLauncher-release-unsigned.apk`，直接在 Actions 页面下载 Artifact 即可安装测试。

### 2. 本地编译
```bash
# 1) 克隆并编译 Google Cardboard OSS SDK v1.36.0
./scripts/build_cardboard_sdk.sh

# 2) 编译 VRLauncher Debug APK
gradle :app:assembleDebug
```
