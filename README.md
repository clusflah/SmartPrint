# 智印助手 (SmartPrint)

原生 Android 离线打印、多合一扫描与 OCR 识字助手（Kotlin + Jetpack Compose + Native UVC C++），无需 Google Play 服务，适配惠普、佳能、爱普生、兄弟、奔图等主流家用/办公 A4 打印机与多功能一体机。

## 核心功能

- **多协议直连打印**
  - Wi-Fi 自动发现（mDNS/IPP/IPPS/RAW 9100）与手动 IP 探测
  - USB OTG 直连打印（IPP-over-USB / PCL 5e Raster）
  - 智能驱动匹配引擎：原生 PDF、PCLm、PWG Raster、URF、PCL 5e
  - 支持 PDF、Word (`.doc` / `.docx`)、图片、纯文本及微信/QQ/WPS「用其他应用打开」与 Android 系统打印服务
  - 支持双面打印、黑白/彩色切换、页码范围、份数、打印测试页

- **拍照 / 高拍仪 / 一体机文档扫描**
  - **自动边缘识别与透视矫正裁剪**：拍照或高拍仪抓拍后自动检测纸张四角并做梯形校正，输出方正整齐页面
  - **交互式四角微调编辑器**：支持拖动四角与边线中点微调，带九宫格辅助线与实时 2.6× 十字放大镜
  - **局部自适应去阴影增强**：消除书脊暗影与受光不均，自动增白纸底、锐化文字
  - **Wi-Fi / USB eSCL (AirScan)** 平板及 ADF 自动输稿器扫描
  - **USB OTG UVC 高拍仪**：原生 C++ 实时视频流、分辨率切换、3 秒定时连拍
  - 导出高清多页 A4 PDF 或 JPEG，或一键直接打印/复印

- **100% 离线中英文 OCR 识字**
  - 基于端侧离线中文 + 英文模型，无需联网、无需 GMS
  - 支持自由编辑校对，导出 `.txt`、`.docx`（Word）或双层可搜索 PDF，或排版为干净 A4 文稿直接打印

## 构建方式

需要 JDK 17+ 与 Android SDK (API 36) + NDK 27：

```bash
./gradlew testDebugUnitTest assembleDebug
```

构建签名正式版 APK 请在项目根目录配置 `keystore.properties`（或环境变量 `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`）：

```bash
./gradlew assembleRelease
```
