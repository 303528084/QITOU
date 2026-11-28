# 技术架构

## 媒体链路

```text
OPPO Car+ / 荣耀车联 / vivo 智能车载等 CarLife 发送端
  -> 本机 CarLife 车机端口 7240/8240/9240/9241/9340
  -> H.264 解码与应用内控制画面
  -> 根据所选车机协议输出
     - 通用 PXC：上报尺寸 H.264 -> EasyConn / PXC -> 兼容 MotoPlay 仪表
     - 九号 5 寸：848×480@20 H.264 -> 私有 RTP / UDP
     - 九号 7 寸：1024×600@25 H.264 -> 私有 KCP / UDP
     - 九号 4.3 寸：480×272@10 JPEG -> 私有 JPEG RTP / UDP
```

九号三个型号均为实验性实现，尚不保证实车出画与稳定性。手机预览、发送包数或心跳回应
均不是仪表已成功解码的证据。传输协议由持久化的型号选择决定，不由 SSID 推断。
运行中切换型号只保存配置，重新连接后才切换输出链路。

荣耀路线必须从荣耀车联的“无线 WLAN 连接”页点击“开始连接”，以创建荣耀 CarConnect
的真实车联展示与投送 Surface。

荣耀流程还要求先完成系统蓝牙连接。推荐直接连接车机蓝牙；即使声音输出选择
手机，荣耀车联建立 CarLife 连接时仍可能依赖已连接的蓝牙链路。

vivo / iQOO 优先打开智能车载的“百度 CarLife+ Wi-Fi Direct”连接页，由用户点击
“开始连接”创建手机侧展示会话；入口能够打开不代表特定车机已兼容。

## 主要模块

- `CarPlusVideoReceiver`：接收手机侧车联应用暴露的 CarLife 视频和音频数据。
- `MiniVideoPipeline` / `AaCompositor`：解码、缩放、合成并重新编码投送画面。
- `MotoAudioPlayer`：播放媒体和导航 PCM，并处理手机或车机 A2DP 路由。
- `MotoWifi`：复用与目标 SSID 匹配的普通 Wi-Fi，或通过 `WifiNetworkSpecifier` 连接热点；协调 P2P 恢复与网络状态。
- `MotoP2p`：P2P 发现、配对、当前组检查与已有组恢复；允许没有普通 `Network` 的接口地址路径。
- `MotoLink`：处理 EasyConn / PXC 握手、心跳和投送连接；端口冲突时退避重试。
- `PxcPortDiagnostics`：尽力记录冲突端口的连接状态、UID 与可见包名；系统限制时记录无法读取。
- `InstrumentProjectionProfiles` / `InstrumentSelectionStore`：型号、协议和默认源尺寸配置。
- `NinebotOutput` / `Kcp` / `NinebotUdpSocket`：九号实验性分包、可靠传输、非阻塞 UDP、心跳与路由重绑定。
- `NinebotHeartbeatSession`：匹配当前会话已发送心跳计数，区分兼容回应与仅通用回应。
- `BluetoothA2dpKeeper`：检查已配对的 CFMOTO A2DP，并尝试恢复连接。
- `CarPlusBridgeService`：承载前台服务、连接协调和息屏保活。

## 显示与音频

- 源画面分辨率以手机车联实际送流为准，并在变化时同步更新合成参数。
- 正常投送等待车机通过 PXC 上报真实画布尺寸后再创建编码器，不在连接前写死 450MT 尺寸。
- 默认采用等比完整显示（`FIT`），不同宽高比的车机只产生黑边，不裁掉左右内容。
- 每个已保存车辆可独立配置 `FIT`、`FILL` 或 `STRETCH`，并可设置上、下、左、右安全边距；安全区外的编码画布保持黑色。
- PXC `capture` 中的尺寸、FPS、编码器字段和扩展标志会参与编码协商；未知控制/媒体命令与原始配置片段写入脱敏诊断日志。
- CarLife 源分辨率请求与车机输出分辨率相互独立，支持预设及自定义偶数尺寸；实际码流仍以 SPS/MediaCodec 上报为准。
- 通用 PXC 将车辆上报尺寸保存到对应车辆配置；默认同步为下一次连接的源请求，不自动重启当前 CarLife。手动覆盖后不再被上报值改写。
- 切换九号型号时写入对应源请求，之后允许手动覆盖；重新连接同一型号保留手动值。本地 CarLife 单独使用手机显示尺寸请求。
- 九号 4.3 寸通过独立 ImageReader 获取输出画布并编码 JPEG，不依赖可见的手机预览；静态画面也按输出帧率重复发送。
- 模拟输出不建立车机链路，使用车辆上报缓存、型号预设或适用的自定义画布；本地车联也不向仪表发视频。
- 输入解码按硬件优先顺序尝试并在启动失败时回退；输出编码优先硬件 Surface 编码器，H.264 Level 与码率按尺寸/帧率计算。
- 手机内两张预览最多刷新 20 FPS，车机编码输出不受预览限帧影响。
- 音乐与导航使用独立 `AudioTrack`。
- 默认跟随手机媒体路由；用户可显式选择车机 A2DP。
- A2DP 不可用时不会静默回退，避免声音意外从手机扬声器播放。

## 权限

- Android 13+：附近 Wi-Fi、通知，以及扫码时需要的相机权限。
- Android 12+：车机蓝牙所需的 `BLUETOOTH_CONNECT`。
- Android 12 及以下：Wi-Fi 网络连接所需的定位权限。
- Android 11 及以下：旧版蓝牙权限。

当前 `targetSdk` 为 36。后续升级到 `targetSdk` 37 时，需要按 Android 17
本地网络权限要求加入并运行时申请 `ACCESS_LOCAL_NETWORK`。
