![Alibi, Witness every moment](readme_content/banner.webp)

# Alibi（增强二改版）

基于开源项目 [Myzel394/Alibi](https://github.com/Myzel394/Alibi) 的二次优化版本。在保持离线隐私与低功耗后台循环录制理念的基础上，完成现代构建栈升级、移除重型 FFmpeg 依赖并迁移至 Jetpack Media3、新增 4K 60fps 硬件能力适配、防强杀 fMP4、关键分片打标与裁剪导出、内置历史记录库与播放器等增强功能。

- **二改版仓库**：[zqf1120qr/Alibi](https://github.com/zqf1120qr/Alibi)
- **原版仓库**：[Myzel394/Alibi](https://github.com/Myzel394/Alibi)

---

## 核心二改亮点

### 1. 现代构建基线与极致瘦身
- 构建技术栈升级至 **Gradle 8.13 / AGP 8.11.1 / Kotlin 2.1.21 / compileSdk 36 / targetSdk 35**（支持 JDK 21 直接编译与 16 KB 内存页大小对齐）。
- **彻底移除 `ffmpeg-kit-full-gpl`**，全面迁移至原生 **`MediaExtractor` + `MediaMuxer` / AAC-ADTS / AMR 无损直拼** + **Jetpack `Media3 Transformer`** 硬件加速兜底。
- 实测正式签名 **Release APK 体积仅 ~4.3 MB**（含 R8 混淆与资源压缩）：

| APK 变体 | 实测大小 |
| :--- | :---: |
| `app-arm64-v8a-release.apk` | **4.27 MB** |
| `app-armeabi-v7a-release.apk` | **4.27 MB** |
| `app-x86_64-release.apk` | **4.29 MB** |
| `app-universal-release.apk` | **4.54 MB** |

> 对比移除 FFmpeg 之前的 Debug 包：`arm64-v8a` 从 **58.19 MB → 26.11 MB（↓ 55.1%）**，`universal` 从 **100.78 MB → 26.37 MB（↓ 73.8%）**。

### 2. 稳定性加固与防强杀容灾
- **防强杀 fMP4 录像模式**（可选开关）：基于 `Media3 FragmentedMp4Muxer` + Camera2 + `MediaCodec`，每 1.5 秒写入一次 `moof` fragment 索引；即使分段未结束时遭遇系统 `SIGKILL` 强杀也能恢复已写入画面（开启后无需再依赖极短分段时长防丢）。
- **外部相机抢占告警与自动恢复**：监听 `VideoRecordEvent.Finalize` 错误、`cameraInfo.cameraState` 与 `CameraManager.AvailabilityCallback`；录像中被系统相机等抢占时保护当前分片并警示通知，硬件释放后自动重建会话恢复录像。
- **核心缺陷修复**：
  - 修复 `CameraPreview` 误杀后台录像用例（移除进程级 `unbindAll()`）。
  - 导出异常不再静默吞错（迁移至 `viewModelScope` + `Dispatchers.IO` 并弹窗提示、保留分片）。
  - 修复文件保存对话框配置变更空指针与主线程拷贝 ANR。
  - 修复循环分片清理边界偏移、锁定释放判空保护及音视频切分片竞态。
  - 修复生物识别应用锁单次未通过即中断流程、伪装通知启动瞬间闪现真实标题。
  - 修复可用空间估算误报、外部目录权限校验失效与 MediaStore 参数化 SQL 安全性。
  - 修复多语言占位符格式化 Lint 问题并清理废弃 API 与反模式刷新 Hack。

### 3. 4K 60fps 解锁与旗舰机适配
- 设置页内置**相机硬件能力实时探测**，分别展示 CameraX `VideoCapabilities`、Camera2 标准通道与高速通道真实支持的分辨率与 FPS 范围。
- 智能帧率区间匹配与 `FallbackStrategy` 降级提示，避免硬锁 `Range(60, 60)` 导致的黑盒失败。
- 当 CameraX 被厂商 ROM 限制至 1080p/30fps 时，自动切换 **Camera2 + `MediaRecorder` 高规通道**解锁硬件支持的 4K / 60fps。
- 录制期间按生命周期管理 `PARTIAL_WAKE_LOCK`，内置电池优化白名单与国产 ROM（如 Xiaomi HyperOS）后台保活引导，并补全 Android 12+ `BLUETOOTH_CONNECT` 运行时权限申请。

### 4. 存储解耦与默认导出位置
- 临时环形分片统一写入**应用私有高速目录**，不在系统相册/媒体库残留临时碎片或 `IS_PENDING` 记录。
- 设置页新增「**默认导出位置**」配置，支持三种模式：
  1. **每次保存时询问**（系统文件选择器）
  2. **系统媒体库（一键归档）**
  3. **固定自定义目录（SAF 一次授权）**，目录失效时自动降级提示。

### 5. 快捷触发、裁剪管理与进阶增强
- **快捷触发与紧急保存**：通知栏新增「立即保存」「打标保护」按钮（**伪装通知模式下自动隐藏以防露馅**）；支持桌面长按快捷方式（录音 / 录像 / 立即保存 / 历史库）、下拉控制中心 Quick Settings 磁贴及前台**双击音量下键打标保护**。
- **关键时刻打标与自定义时长裁剪导出**：录制中一键锁定关键分片免于循环覆盖；保存前支持按「全部 / 最近 1 分钟 / 5 分钟 / 10 分钟 / 30 分钟 / 仅已打标 / 自定义区间滑块」筛选导出。
- **应用内导出历史记录库与内置播放器**：支持全部/音频/视频筛选、空间统计、分享、重命名、删除、失效记录清理，内置基于 `Media3 ExoPlayer` 的播放器（进度拖动与 `1.0x / 1.5x / 2.0x` 倍速）。
- **零间隙音频引擎（可选）**：基于 `AudioRecord` + `MediaCodec` AAC-LC 实现零间隙原子切分片，内置可选 **静音跳过（VAD）** 与可调分贝门限。
- **隐私与自动化**：音/视频录制界面支持**纯黑低亮度防窥遮罩**（双击或长按退出）；支持**低电量自动保存并安全停止**（关闭 / 5% / 10% / 15%）。

> 详细规划与各阶段任务清单见 [OPTIMIZATION_AND_FEATURES.md](OPTIMIZATION_AND_FEATURES.md)。

---

## 本地构建与 Release 签名

1. 环境要求：**JDK 17 / 21**、Android SDK（`compileSdk 36` / `targetSdk 35`）。
2. 运行单元测试与 Debug 构建：
   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```
   （Windows 使用 `.\gradlew.bat`）
3. 导出签名 **Release APK**：
   - 将你的签名文件（如 `alibi-release.jks`）置于项目根目录，并在根目录创建 `key.properties`（**已在 `.gitignore` 中排除，切勿提交到仓库**）：
     ```properties
     storeFile=alibi-release.jks
     storePassword=YOUR_STORE_PASSWORD
     keyAlias=YOUR_KEY_ALIAS
     keyPassword=YOUR_KEY_PASSWORD
     ```
   - 执行构建：
     ```bash
     ./gradlew assembleRelease
     ```
   - 产物输出路径：`app/build/outputs/apk/release/`

---

## 开源协议与致谢

- 本项目遵循 **GPLv3** 开源协议，详见 [LICENSE](LICENSE)。
- 感谢原作者 [Myzel394](https://github.com/Myzel394) 及其开源项目 [Myzel394/Alibi](https://github.com/Myzel394/Alibi)。原项目保留的捐赠与联系方式常量仍保留于源码 `app/src/main/java/app/myzel394/alibi/ui/Constants.kt` 中。
