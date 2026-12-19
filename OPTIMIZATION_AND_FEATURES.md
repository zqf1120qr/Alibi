# Alibi 二改优化与功能规划文档

> 基于当前代码库全量梳理与实测构建结果整理。  
> 当前技术栈基线已完成升级：**Gradle 8.13 / AGP 8.11.1 / Kotlin 2.1.21 / compileSdk 36 / targetSdk 35 / FFmpeg-Kit 8.1.9**（支持本地默认 JDK 21 直接编译与 16 KB 页大小对齐）。

---

## 专题深度分析：重点关注的三大核心问题

### 专题 A：按片段录制后合并，这个逻辑是否清晰合理？
- **结论：整体架构思想非常合理（属于行车记录仪/后台环形缓冲的工业界标准方案），但当前代码的落地实现有 4 处明显短板需要重整。**
- **为什么必须分段后合并（合理性）**：
  1. **防损坏容错**：若全程只写单个 MP4/M4A 文件，一旦后台被杀、断电或崩溃，容器索引（如 MP4 `moov atom`）来不及写入，整段文件会彻底无法播放；分段后最多仅损失正在写入的最后 1 个切片。
  2. **低开销环形淘汰**：后台持续保留最近 30 分钟只需按文件粒度直接删除过期序号文件（`deleteRecordings(range)`），无需像单文件那样不断做大文件头部截断重写。
  3. **按需付出合并成本**：平时后台只做极低功耗的顺序写入，只有用户真正触发“保存”时才集中拼接。
- **当前实现不合理/可优化之处**：
  1. **中间切片路径耦合过重**（`BatchesFolder.kt`、`VideoBatchesFolder.kt`）：允许直接将临时循环切片写到系统公共相册/录音库（`MEDIA`）或 SAF 外部目录（`CUSTOM`），不仅要维护三套复杂读写删除代码、在媒体库留下 `IS_PENDING = 1` 垃圾碎片，还会大幅拖慢拼接读取。**建议改为：临时环形缓冲统一存放在应用私有目录，仅在最终导出成片时再写入用户指定目录或 MediaStore。**
  2. **切分片“先停再开”导致断层与漂移**（`AudioRecorderService.kt:42-58`、`VideoRecorderService.kt:125-139`）：每周期停掉旧录制再启新录制会丢失接缝音频/视频帧，且仅靠固定频率定时器递增 `counter` 计算总时长，一旦暂停、卡顿或相机重连就会与真实时间轴产生偏差。**建议记录每个分片的真实起止时间戳与状态元数据，结合实际分片时长计算拼接进度。**
  3. **合并失败降级为重度软编试错**（`VideoBatchesFolder.kt:159-180`）：当前靠 19 组参数依次重试（甚至包含重复项），一旦无损 `-c copy` 失败就跌落至 CPU 软编 `libx264`/`libx265`，手机端极慢且发热严重。**建议保证同轮分片编码格式一致，优先走无损 `concat` 或原生 `Media3 Transformer` 硬件合并。**
  4. **锁文件与清理边界 Bug**（`IntervalRecorderService.kt:31-42, 95-104`）：见下文 P1 #8。

---

### 专题 B：为什么视频最高像是 1080p、没有 4K 60fps？能否解锁？
- **结论：代码里其实定义过 `Quality.UHD`（超高清）和 `60` fps，但因 4 层设计/系统限制导致用户实际用不到 4K 60fps，完全可以优化解锁。**
- **根因定位**：
  1. **UI 默认隐藏且缺少分辨率标注**（`SettingsScreen.kt:154`、`VideoRecorderQualityTile.kt:41`、`values-zh/strings.xml:130`）：视频分辨率和帧率都折叠在默认关闭的**“高级设置”**开关里；且列表中仅写“超高清 / 全高清 / 高清”，未标明 `4K (2160p)` / `1080p` / `720p`，极易被忽略。
  2. **CameraX `Quality.UHD` 被厂商屏蔽或静默回落 1080p**（`AppSettings.kt:473-478`、`VideoRecorderService.kt:161-171`）：
     - 代码使用 `QualitySelector.from(Quality.UHD)`（且未配置 `FallbackStrategy`），默认未选时用 `Quality.HIGHEST`。
     - 很多厂商 ROM（如部分小米、OPPO、vivo、三星机型）仅把 4K / 4K60fps 开放给系统相机或 Camera2 高速流配置，在 CameraX 标准 `QualitySelector` 查 `CamcorderProfile` 时最高只暴露到 `FHD (1080p)`；且选了 `UHD` 若当前组合不支持，会直接触发绑定异常报错（`VideoRecorderService.kt:207`）或 `HIGHEST` 选到 1080p。
  3. **帧率锁定 `Range(60, 60)` 过死**（`VideoRecorderService.kt:175-178`）：代码直接调用 `setTargetFrameRate(Range(frameRate, frameRate))`。很多设备仅支持 `[30, 60]` 或只在特定分辨率下开放 `[60, 60]`，强行传 `[60, 60]` 易导致 CameraX Session 配置失败或被系统静默降到 30fps。
  4. **未做设备硬件能力实时探测**：设置页选项（`AVAILABLE_QUALITIES`、`EXAMPLE_FRAME_RATE_VALUES`）全为静态写死，不校验前后摄各自真实支持的分辨率、帧率范围及所需高码率（4K 60fps 通常需要 40~80+ Mbps）。
- **可行的优化方案**：
  1. **直观 UI 与能力探测**：将分辨率标注为 `4K (2160p)`、`1080p`、`720p` 等；在设置页利用 `Recorder.getVideoCapabilities(cameraInfo)` 与 `CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` **动态查询并标记当前手机前后摄各自支持的分辨率与帧率范围**（区分系统已开放 vs 硬件/ROM 限制）。
  2. **高规录像通道解锁（针对厂商屏蔽 CameraX `UHD` 的机型）**：当 CameraX `QualitySelector` 最高只给 1080p、但 Camera2 `StreamConfigurationMap.getOutputSizes(MediaRecorder::class.java)` 实际支持 `3840x2160 @ 60fps` 时，可通过 `Camera2Interop` / `ResolutionSelector` 或增加一层 **Camera2 + `MediaRecorder` 高规录制引擎**（直接配置 `3840x2160`、`captureRate = 60` 与高码率编码），真正跑满相机硬件能力。
  3. **智能帧率范围匹配与降级提示**：不再硬塞 `Range(60, 60)`，而是从设备支持的合法 FPS 列表中优先匹配 `[60, 60]`，其次 `[30, 60]`；绑定失败时配合 `FallbackStrategy` 安全回退并通过通知/弹窗告知当前实际生效规格，避免黑盒失败。
  4. **针对小米 17 Pro（HyperOS 4）的专项适配要点**：
     - 小米系统相机内部使用了 MIUI/HyperOS 私有扩展接口，部分高阶特性仅限系统相机；但第三方应用在标准 **Camera2 `StreamConfigurationMap` / `EncoderProfiles`** 上通常可查询到 `3840x2160` 乃至 `60fps` 能力，反而在 CameraX 默认 `QualitySelector` 下容易被屏蔽或只报到 `1080p`。
     - **实机落地策略**：先在设置页增加“相机硬件能力诊断”展示（同时列出 CameraX `Quality` 与 Camera2 支持的 `3840x2160` + FPS 范围）；若实测 CameraX `UHD` 不可用或锁 30fps，即为高规模式切换到 **Camera2 + `MediaRecorder` / `MediaCodec`** 录制通道；同时需留意 HyperOS 4 对后台长期高功耗录像的温控降频及后台相机权限策略（确保 `FOREGROUND_SERVICE_TYPE_CAMERA` 前台服务合规且引导加入 HyperOS“无限制”省电策略与自启动白名单）。

---

### 专题 C：录制期间打开系统相机再关闭，Alibi 不会恢复抢回摄像头导致黑屏且无通知提示，能否优化？
- **结论：完全可以优化！代码目前完全没有监听“相机被外部抢占”和“外部释放后重连恢复”，且 `CameraPreview.kt` 自身也存在误解绑问题。**
- **根因定位**：
  1. **缺少 `VideoRecordEvent.Finalize` 错误处理**（`VideoRecorderService.kt:134-138`）：录像事件回调仅处理了服务处于 `STOPPED`/`PAUSED` 时的 `Finalize`，完全忽略了 `event.hasError()`（如外部相机抢占引发的 `ERROR_SOURCE_INACTIVE` / `ERROR_CAMERA_IN_USE`）。
  2. **缺少相机状态与系统可用性监听**（`VideoRecorderService.kt`）：未观察 `camera.cameraInfo.cameraState`（CameraX 提供的 `CLOSED` / `ERROR_CAMERA_IN_USE` / `ERROR_MAX_CAMERAS_IN_USE` 状态流），也未注册系统 `CameraManager.AvailabilityCallback`。当系统相机打开夺走摄像头后，Alibi 的定时分片循环仍在空转，但底层 CameraX 会话已断开且未触发重新绑定，于是后续分片全部失败或变黑屏，同时通知栏仍显示正常录像。
  3. **额外诱因：`CameraPreview.kt` 误杀后台流**（`CameraPreview.kt:42`）：当用户回到 Alibi 前台预览画面时，`CameraPreview` 调用 `cameraProvider.unbindAll()` 会把后台正在录制的 `videoCapture` 用例强行解绑。
- **Android 系统机制边界**：
  - 按 Android 相机抢占规则，前台可见相机（如系统相机）优先级高于后台服务，Alibi **无法阻止**系统相机打开时抢走摄像头，也不能在系统相机仍处于前台时强行反抢。
  - **但只要系统相机关闭或切走并释放摄像头，Alibi 就能立刻感知并自动重连恢复录像！**
- **完整优化方案**：
  1. **被抢占瞬间即时告警与保片**：
     - 监听 `camera.cameraInfo.cameraState` 与 `VideoRecordEvent.Finalize.hasError()`。
     - 检测到 `ERROR_CAMERA_IN_USE` / `ERROR_MAX_CAMERAS_IN_USE` / 硬件断开时，立刻将当前被中断分片落盘保护（标记异常分片，避免黑屏垃圾帧破坏后续拼接），并将前台通知更新为**警示状态**（如“摄像头已被其他应用占用，录像暂停等待恢复”），可选触发通知震动/横幅提醒（兼容伪装通知设置，由用户决定是否显性提示）。
  2. **硬件释放后自动夺回与重建会话**：
     - 在 `VideoRecorderService` 中注册 `CameraManager.AvailabilityCallback`，监听目标 `cameraId` 的 `onCameraAvailable(cameraId)` 回调（并结合防抖延迟约 `300~500ms` 避免系统相机切换前后摄瞬间反复触发）。
     - 一旦收到摄像头恢复可用通知且服务仍处于 `RECORDING`（非用户手动暂停/停止），自动清理失效会话、重新调用 `bindToLifecycle(...)` 打开相机并启动新分段录像（若遇短暂忙锁则做 2~3 次指数退避重试），同时更新通知提示“已重新连接摄像头并恢复录像”。
  3. **修复 `CameraPreview` 与服务共用相机冲突**：移除 `CameraPreview.kt` 中的 `unbindAll()`，改为仅在服务统一协调下绑定或只解绑预览用例本身。

---

### 专题 D：设置页增加“默认导出位置”，告别每次录制结束手动选路径
- **现状痛点**（`AppSettings.kt:42`、`SaveFolderTile.kt`、`RecorderEventsHandler.kt:194-227`）：
  1. 当前设置里只有一个耦合的 `saveFolder`（“保存文件夹”）：默认值为 `null`（`BatchType.INTERNAL`，内部私有目录）。保持默认时虽然隐私性高且不污染相册，但每次结束录制保存都会弹出系统 `ACTION_CREATE_DOCUMENT` 文件选择框，**每次都要手动选路径和确认保存**。
  2. 如果为了不弹窗而把 `saveFolder` 改为 `MEDIA` 或 `CUSTOM`（SAF 外部目录），又会导致**所有临时分片和中间文件全部混写在外部公共目录/相册里**，不仅 SAF 读写极慢，还会在系统媒体库留下临时碎片。
- **优化设计（解耦“临时缓冲目录”与“默认导出位置”）**：
  1. **临时循环分片固定存私有目录**：所有进行中的音频/视频环形片段默认写入应用内部私有目录（高速、安全、免 SAF 句柄开销、不污染系统媒体库）。
  2. **设置页新增“默认导出位置”配置项**（`AppSettings` 新增如 `exportFolder: String?` / `exportMode` 配置）：
     - **模式 1：每次保存时询问**（保留原 `CreateDocument` 弹窗）。
     - **模式 2：系统媒体库（一键归档）**：自动写入 `MediaStore` 标准公共路径（音频至 `Recordings/Alibi` 或 `Music/Alibi`，视频至 `Movies/Alibi` 或 `DCIM/Alibi`），写入完成后清除 `IS_PENDING`，相册和系统文件管理立即可见。
     - **模式 3：固定自定义目录（SAF 一次授权）**：通过 `ACTION_OPEN_DOCUMENT_TREE` 一次选取目标文件夹并持久化 `takePersistableUriPermission`；之后每次保存直接拼接并静默写入该默认目录，不再弹窗。
  3. **交互与兜底体验**：
     - （可选）支持**音频与视频分别设置默认导出位置**，以及**“停止录制后自动导出”**开关。
     - 导出完成后通过 Snackbar 提示保存成功并附带“打开目录 / 立即播放”按钮；若用户手动删掉了已授权目录或权限失效，自动降级为弹窗保存并提醒重新授权。

---

## 一、待修复 Bug 与稳定性加固清单

按风险等级分为 **P0（高危/阻断/数据丢失）**、**P1（功能缺陷/逻辑漏洞）**、**P2（代码卫生/构建警告/性能）**。

### P0：高危与核心稳定性问题

#### 1. 导出拼接异常被静默吞掉，用户无感知
- **代码位置**：`app/src/main/java/app/myzel394/alibi/ui/components/RecorderScreen/organisms/RecorderEventsHandler.kt`（L152-L240，尤其是 L228-L229）
- **问题分析**：
  - `catch (error: Exception)` 块中仅写了 `Log.getStackTraceString(error)`，该方法**只返回字符串而不会写入 Logcat**，也未通知 UI 弹出错误提示；最终直接进入 `finally` 关掉进度弹窗，导致合成失败时用户误以为保存成功且无任何日志可查。
  - 导出过程通过裸 `thread { runBlocking { ... } }` 启动，脱离了 Compose 与 ViewModel 的生命周期管理，页面销毁或配置变更时容易产生状态错乱。
- **修复方案**：
  - 将拼接导出逻辑下沉至 ViewModel 协程作用域（`viewModelScope.launch(Dispatchers.IO)`）。
  - 捕获异常时使用 `Log.e(...)` 记录完整堆栈，并通过 Snackbar/Dialog 向用户明确提示失败原因（如存储不足、编解码失败、权限丢失）及保留临时分片供重试。

#### 2. 音频分片切换间隙丢声与硬件抢占冲突
- **代码位置**：`app/src/main/java/app/myzel394/alibi/services/AudioRecorderService.kt`（L42-L58、L230-L240）
- **问题分析**：
  - `startNewCycle()` 先构造并 `prepare()` 新的 `MediaRecorder`，**之后**才调用 `resetRecorder()` 停止释放旧 `MediaRecorder`（同时 `resetRecorder()` 内部又会执行 `clearAudioDevice()` 与 `batchesFolder.cleanup()`），再重新 `startAudioDevice()` 并 `newRecorder.start()`。
  - 在多数单麦克风独占的 Android 设备上，旧录音器尚未释放时 `prepare()` 新实例会直接失败；此外“停旧再启新”存在数百毫秒静音空窗期，导致循环分段接缝处丢字。
- **修复方案**：
  - 短期方案：先优雅停止/释放旧 `MediaRecorder`（注意不要在周期切换时误调用会破坏状态或音频路由的逻辑），再准备并启动新实例，并减少不必要的设备重置。
  - 彻底方案：改为底层 `AudioRecord` 持续采集 PCM 环形缓冲，由后台编码线程按时间片无缝切片写入 `MediaCodec`（AAC/M4A）或 WAV，实现真正**零间隙（Zero-gap）**分片。

#### 3. 视频分片切换竞态与停止阶段超时/异常风险
- **代码位置**：`app/src/main/java/app/myzel394/alibi/services/VideoRecorderService.kt`（L53、L85-L106、L125-L151）
- **问题分析**：
  - `startNewCycle()` 中调用 `stopActiveRecording()` 后立即开启下一段 `newRecording.start(...)`，未等待上一段 `VideoRecordEvent.Finalize` 完成；同时 `_videoFinalizerListener` 在每次切换分片时被重新赋值为新的 `CompletableDeferred`，但仅在 `state == STOPPED || state == PAUSED` 时才会 `complete(Unit)`。
  - 若快速启停或首次初始化尚未完成时触发 `stop()`，可能出现 `_videoFinalizerListener`（`lateinit`）未初始化崩溃，或触发 `CAMERA_CLOSE_TIMEOUT`（20 秒）死等。
- **修复方案**：
  - 明确区分每个 `Recording` 实例的 `Finalize` 状态，使用安全的可空 `CompletableDeferred` 或 `Channel/StateFlow` 管理分片状态机，确保旧分段正确落盘后再解绑释放相机。

#### 4. 相机预览会误杀后台录像服务用例
- **代码位置**：`app/src/main/java/app/myzel394/alibi/ui/components/RecorderScreen/atoms/CameraPreview.kt`（L39-L51）
- **问题分析**：
  - `ProcessCameraProvider` 为应用进程级单例，而 `CameraPreview` 在 `AndroidView.factory` 中调用了 `cameraProvider.unbindAll()` 后再绑定 `previewUseCase`。这会直接把后台 `VideoRecorderService` 正在绑定的 `videoCapture` 用例一并解绑中断，且在切换前后摄像头时不会自动跟随 `cameraSelector` 变化刷新。
- **修复方案**：
  - 由服务侧统一协调 `Preview` 与 `VideoCapture` 的绑定（或仅在明确未录像时单独解绑 `previewUseCase`，避免使用 `unbindAll()`），并通过 `DisposableEffect(cameraSelector, lifecycleOwner)` 安全管理预览生命周期。

#### 5. 文件保存对话框存在空指针崩溃与主线程 ANR 风险
- **代码位置**：`app/src/main/java/app/myzel394/alibi/ui/utils/file.kt`（L17-L45）
- **问题分析**：
  - `rememberFileSaverDialog` 使用 `remember { mutableStateOf<File?>(null) }` 暂存待拷贝文件。打开系统 `CreateDocument` 页面期间若发生内存回收或配置变更（如横竖屏旋转），`file.value` 会重置为 `null`，回调时 `file.value!!.inputStream()` 直接引发 `NullPointerException` 崩溃。
  - 文件拷贝 `inputStream.copyTo(outputStream)` 直接运行在 UI 主线程，大体积视频（几百 MB 至数 GB）保存时会直接卡死界面甚至触发 ANR。
- **修复方案**：
  - 使用 `rememberSaveable` 保存文件路径字符串（而非 `File` 对象），并在 `Dispatchers.IO` 协程中执行流拷贝与异常兜底。

---

### P1：功能异常、存储逻辑缺陷与隐私安全隐患

#### 6. 可用存储空间计算路径错误与硬编码误报
- **代码位置**：`app/src/main/java/app/myzel394/alibi/helpers/BatchesFolder.kt`（L519-L580）
- **问题分析**：
  - 在 `BatchType.MEDIA` 且 Android 10+ 分支（L549-L552）构造了 `File(Environment.getExternalStoragePublicDirectory(...), Media.EXTERNAL_CONTENT_URI.toString())`，把 `content://media/external/video/media` 直接当文件名拼在目录后，且音频/视频均写死了 `VideoBatchesFolder` 常量，导致 `storageManager.getUuidForPath(file)` 极易抛异常。
  - `requiredBytesForOneMinuteOfRecording`（L576-L579）硬编码为 **每分钟 350 MiB**，纯音频录制（通常每分钟 < 2 MiB）也会频繁误报存储不足。
- **修复方案**：
  - `BatchType.MEDIA` 在 Android 10+ 直接查询标准共享存储根目录（如 `Environment.getExternalStorageDirectory()` 或对应的 `Media` 公共目录）获取 UUID。
  - 区分音频与视频，并结合用户配置的比特率/分辨率动态计算每分钟预估占用字节数（音频按码率估算，一般 1~3 MiB/min）。

#### 7. 生物识别应用锁“单次失败即结束流程”
- **代码位置**：`app/src/main/java/app/myzel394/alibi/helpers/AppLockHelper.kt`（L49-L51）
- **问题分析**：
  - `BiometricPrompt.AuthenticationCallback.onAuthenticationFailed()` 中直接执行了 `deferred.complete(false)`。按照 Android 系统规范，该方法仅表示当前这次指纹/面部识别未匹配，系统仍允许用户继续重试，只有在 `onAuthenticationError()`（用户取消、超时或错误次数过多锁定）时认证才算彻底失败。
- **修复方案**：
  - 移除 `onAuthenticationFailed()` 中的 `deferred.complete(false)`（可保留空白或仅记录日志/提示），交由系统弹窗自行引导重试，仅在 `onAuthenticationError()` 中 `complete(false)`。

#### 8. 循环分片清理边界与锁定释放机制隐患
- **代码位置**：`app/src/main/java/app/myzel394/alibi/services/IntervalRecorderService.kt`（L31-L42、L95-L104）
- **问题分析**：
  - `startNewCycle()` 先 `counter += 1`，随后 `deleteOldRecordings()` 计算 `earliestCounter = Math.max(counter - timeMultiplier, lockedIndex ?: 0)` 并删除 `0..earliestCounter`（闭区间）。当 `lockedIndex == null` 时，`earliestCounter` 会把当前保留窗口边界的那一片也多删掉 1 片；若正在保存（`lockFiles()`）耗时较长跨越多个周期，`unlockFiles(true)` 直接删除 `0..<lockedIndex!!`，会漏删导出期间积压的中间分片或存在空指针风险（`lockedIndex!!`）。
- **修复方案**：
  - 统一使用 `0 until earliestCounter`（半开区间）并修正偏移量，且为 `unlockFiles` 增加安全的空值判断与范围校验。

#### 9. MediaStore SQL 字符串拼接风险与 `IS_PENDING` 残留
- **代码位置**：`app/src/main/java/app/myzel394/alibi/helpers/BatchesFolder.kt`（L84-L87、L395-L412、L471）、`VideoBatchesFolder.kt`（L116-L130）
- **问题分析**：
  - `queryMediaContent`、`getOrCreateMediaFile` 使用字符串拼接构造 `selection`（而非 `?` 占位符 + `selectionArgs`）；`deleteRecordings(range)` 在待删除列表为空时甚至拼出 `DISPLAY_NAME IN ()` 引发 SQLite 异常并依赖 `try-catch` 兜底。
  - `VideoBatchesFolder` 在 `MEDIA` 模式下创建了 `IS_PENDING = 1` 的媒体记录，分片清理时难以统一清掉挂起记录。
- **修复方案**：
  - 所有 `ContentResolver` 查询/删除条件改用参数化 `?` 绑定，并在 `deletableNames.isEmpty()` 时提前 `return`。
  - 如非必要，在内部存储目录（`BatchType.INTERNAL`）缓存临时分片，仅在用户保存最终导出结果时再写入 `MediaStore` 或 SAF 目标目录，可彻底规避临时分片污染系统媒体库与 `IS_PENDING` 问题。

#### 10. 自定义目录可访问性检查失效 & 权限处理细节遗漏
- **代码位置**：`app/src/main/java/app/myzel394/alibi/helpers/BatchesFolder.kt`（L581-L599）、`SaveFolderTile.kt`（L99）
- **问题分析**：
  - `BatchesFolder.canAccessFolder` 被注释掉实际校验逻辑，直接固定 `return true`；若用户删除或取消授权外部目录，直到开始录制或导出才会失败。
  - `SaveFolderTile.kt:99` 判断 `if (path != null && path != RECORDER_MEDIA_SELECTED_VALUE)` 遗漏了 `RECORDER_INTERNAL_SELECTED_VALUE` 分支，可能对内置标识符执行 `takePersistableUriPermission`。
- **修复方案**：
  - 使用 `DocumentFile.fromTreeUri(context, uri)` 配合 `canRead() && canWrite()` 及 `contentResolver.persistedUriPermissions` 实现真实可写性检查；同时补全特殊常量判断。

#### 11. 伪装通知在服务启动瞬间会闪现真实录音标题
- **代码位置**：`app/src/main/java/app/myzel394/alibi/services/RecorderNotificationHelper.kt`（L101-L111）
- **问题分析**：
  - 前台服务刚拉起时调用 `buildStartingNotification()`，固定使用默认的 `R.string.ui_audioRecorder_state_recording_title`（“正在录音/录像”），未读取用户配置的伪装标题/内容/图标（`details`），直到进入 `RECORDING` 状态才更新，通知栏会短暂闪烁暴露隐私。
- **修复方案**：
  - 在 `buildStartingNotification()` 中优先使用 `details?.title`、`details?.description` 与 `getIconID()`。

#### 12. 后台保活与国产 ROM 兼容性不足
- **代码位置**：`RecorderService.kt`、`IntervalRecorderService.kt`、`AndroidManifest.xml`
- **问题分析**：
  - 未使用 `PowerManager.WakeLock`（`PARTIAL_WAKE_LOCK`），且缺少引导用户关闭电池优化（忽略电池优化 / 后台自启动说明）的入口。息屏几分钟后，国产系统易冻结 `ScheduledExecutorService` 定时器导致切片停滞。
  - Android 12+ 蓝牙外接麦克风枚举与通信切换缺少 `BLUETOOTH_CONNECT` 运行时权限声明与申请引导。
- **修复方案**：
  - 录制期间合理持有并按生命周期释放 `PARTIAL_WAKE_LOCK`；在设置或引导页增加“后台保活 / 电池优化白名单”检查项；补充 Android 12+ 蓝牙麦克风相关权限申请。

---

### P2：构建警告、API 废弃与代码质量问题

#### 13. 多语言字符串非定位格式化警告（影响 Release Lint）
- **代码位置**：`app/src/main/res/values/strings.xml` 及 `values-zh`、`values-af`、`values-hu`、`values-pt`、`values-it`、`values-cs`、`values-pl`、`values-fi` 等
- **问题分析**：编译期 `mergeDebugResources` 报出大量 `Multiple substitutions specified in non-positional format` 警告（多参数占位符未写成 `%1$s`、`%2$s`），不仅存在部分语序反转语言插值错位问题，还会导致 `assembleRelease` 默认 Lint 报错失败。
- **修复方案**：统一核对并将所有含多个 `%s`/`%d` 的字符串修订为定位符 `%1$s`、`%2$s`。

#### 14. Kotlin 编译警告与废弃 API 清理
- **代码位置与清单**：
  - **泛型强制转换警告（Unchecked cast）**：`BaseRecorderModel.kt:70`、`RecorderEventsHandler.kt`（L257, 264, 307, 314）、`AudioRecordingStatus.kt:175`、`VideoRecordingStatus.kt:253` —— 建议重新梳理 `BaseRecorderModel` 泛型接口或抽取非泛型动作回调接口消除强转。
  - **废弃 API 替换**：
    - `AudioRecorderService.kt`：`startBluetoothSco()` / `stopBluetoothSco()`、`MediaRecorder()` 无参构造。
    - `CameraPreview.kt:23` & `force-update.kt:37`：`androidx.compose.ui.platform.LocalLifecycleOwner` 迁移到 `androidx.lifecycle.compose.LocalLifecycleOwner`。
    - `StartRecording.kt:204`：`ClickableText` 迁移为 `Text` + `AnnotatedString` + `LinkAnnotation`。
    - `Theme.kt:61`：`window.navigationBarColor` 在 Android 15 废弃，建议全面迁移到 `ComponentActivity.enableEdgeToEdge()`。
  - **集合与参数隐患**：
    - `microphone-info.kt:10-35`：`ALLOWED_MICROPHONE_TYPES` 中 `if (...) TYPE_... else {}` 混入了 `Unit`，应改为 `buildSet { ... }`；`L65` 同样误用了 `Log.getStackTraceString(error)` 未打印日志。
    - `EditNotificationInput.kt:47, 50`：`onShowOngoingChange`、`onIconChange` 参数未绑定到编辑 UI。
    - 多处未使用变量/参数：`AppLockHelper.kt:37`（`mainExecutor`）、`CustomNotificationTile.kt:27`（`dataStore`）、`BatchesFolder.kt:581` 等。

#### 15. 非正规 Compose 刷新 Hack（耗电与重绘问题）
- **代码位置**：`app/src/main/java/app/myzel394/alibi/ui/effects/force-update.kt`（L21-L67）
- **问题分析**：`rememberForceUpdate` 与 `rememberForceUpdateOnLifeCycleChange` 通过每 100ms 在 `1f` 与 `0.99f` 之间切换 `Modifier.alpha()` 强制触发重组来刷新计时文本（如 `EditNotificationInput.kt:101`）。
- **修复方案**：改用 `LaunchedEffect` 结合协程 `delay(1000L)` 更新整型秒数状态或 `StateFlow` 驱动文案刷新，仅每秒更新一次文本节点。

---

## 二、架构演进与进一步瘦身建议

1. **媒体拼接层瘦身与硬件加速（将包体积从 ~56 MB 压至 ~10-15 MB）**
   - **现状**：`VideoBatchesFolder.kt`（L159-L180，其中 L171 与 L176 重复了 `libx265 -c:a aac`）与 `AudioBatchesFolder.kt`（L167-L174）依赖重型 `ffmpeg-kit-full-gpl` 执行暴力试错拼接，一旦 `-c copy` 失败就会跌落至 CPU 软编 `libx264`/`libx265`，手机端耗时极长且发热严重；同时 `.so` 占了全包 90%+ 体积。
   - **演进路线**：
     - 阶段一：保留当前 `ffmpeg-kit-full-gpl:8.1.9` 确保基础功能可用，同时去重参数并调整录制输出格式使其尽量满足 `-c copy` 无损快速拼接。
     - 阶段二：评估使用 Android 原生 **Jetpack `Media3 Transformer` + `MediaMuxer`** 替代 `ffmpeg-kit`。优点：安装包体积锐减 80% 以上、调用系统硬件编码器（`MediaCodec`）拼接速度极快、发热量低、彻底摆脱第三方二进制 `.so` 维护风险与 GPL 传染限制。
2. **补充自动化测试覆盖**
   - **现状**：`app/src/test` 与 `app/src/androidTest` 仅含默认模板 `ExampleUnitTest.kt` 和 `ExampleInstrumentedTest.kt`。
   - **演进路线**：为分片保留区间计算、文件名生成器、`AppSettings` 序列化兼容、存储空间估算逻辑补全 JUnit 单元测试。

---

## 三、可新增功能规划（二改方向）

### 第一梯队：高价值核心体验增强
1. **通知栏与桌面“一键保存当前缓冲”**：
   - 目前通知栏仅提供暂停/继续（`RecorderNotificationHelper.kt:126`），增加“立即保存最近 N 分钟”按钮及桌面快捷方式（App Shortcuts / Widget），紧急情况下无需解锁进入 App 即可留存证据。
2. **自定义时间段裁剪导出**：
   - 导出前支持选择保存“最近 1 / 5 / 10 / 30 分钟”或拖动时间轴截取指定起止时间段，避免导出冗余内容与冗长拼接等待。
3. **关键时刻打标（Bookmark）与防覆盖保护**：
   - 录制过程中支持点击打标（或摇一摇/音量键标记关键时间点），对关联分片加锁保护，防止在长时间后台运行中被循环清理覆盖。
4. **应用内历史记录库与内置播放器**：
   - 独立的历史导出管理列表（目前仅依赖系统文件管理器或 `lastRecording` 快捷入口），支持应用内试听/回放、重命名、分享、批量清理与存储占用统计。
5. **物理按键 / 快捷方式隐蔽触发**：
   - 支持音量键连按（如无障碍服务或前台广播策略范围内）、快速设置磁贴（Quick Settings Tile）一键启停录制或打标。

### 第二梯队：实用性与智能化拓展
6. **静音跳过 / 声控录制（VAD）**：
   - 音频模式下检测有效人声分贝阈值，自动跳过长时间无声空白，大幅延长有效留存时长并节省存储空间。
7. **本地离线语音转文字（ASR）与关键词检索**：
   - 结合端侧语音识别模型（如 Whisper Tiny/Base 或 Sherpa-ONNX），在导出后生成文字记录与时间轴索引，方便快速定位关键对话。
8. **隐私伪装与暗屏录像增强**：
   - **伪装外壳**：支持应用图标/名称切换或计算器/记事本伪装锁屏入口（需正确密码才进入真实 Alibi 界面）。
   - **熄屏/纯黑遮罩录像**：录像界面支持一键“纯黑低亮度防窥遮罩”，模拟息屏状态同时保持 CameraX 持续录制。
9. **自动化规则**：
   - 支持低电量自动保存并停止录制（防止异常关机丢片）、定时启停、连接指定蓝牙设备自动开始等。

---

## 四、按优先级排序的任务实施计划（Task Roadmap）

> 本计划不设时间约束，严格按**风险优先级与模块依赖关系**依次推进；前面全部 **4 个专题（专题 A / B / C / D）** 及所有已知 Bug / 新增功能均已拆解并映射至具体任务项，可直接按顺序逐项勾选实施。

### 专题与 Phase 映射总览

| 专题 | 核心议题 | 对应任务节点 |
| :--- | :--- | :--- |
| **专题 A** | 分片录制与合并架构优化（无断层切片、私有目录缓冲、真实时长进度、无损合并） | Phase 1 (`Task 1.5`、`1.6`)、Phase 2 (`Task 2.1`)、Phase 3 (`Task 3.3`)、Phase 4 (`Task 4.4`) |
| **专题 B** | 解锁 4K 60fps 与小米 17 Pro（HyperOS 4）高规录像适配 | Phase 3 (`Task 3.1`、`3.2`、`3.3`) |
| **专题 C** | 录制中被外部相机抢占告警、修复预览误杀、释放后自动重连恢复 | Phase 1 (`Task 1.3`、`1.4`) |
| **专题 D** | 设置页新增“默认导出位置”（解耦缓冲与导出，免每次手动选路径） | Phase 2 (`Task 2.1`) |

---

### Phase 1：止血与稳定性底线（最高优先级 · P0）
> **目标**：消除崩溃、静默丢片、预览中断、相机抢占黑屏等最直接影响基础可用性的核心缺陷。

- [x] **Task 1.1｜修复导出异常静默吞错与裸线程问题**（对应 Bug #1）
  - 改动：`RecorderEventsHandler.kt`（将 `thread { runBlocking }` 迁至 `viewModelScope` + `Dispatchers.IO`，将 `Log.getStackTraceString` 改为 `Log.e` 并补充失败提示弹窗）。
  - 验收：导出失败时能看到明确错误提示并保留临时切片，不再静默消失。
- [x] **Task 1.2｜修复文件保存对话框空指针与主线程卡顿**（对应 Bug #5）
  - 改动：`ui/utils/file.kt`（改用 `rememberSaveable` 保存路径字符串，流拷贝放进 `Dispatchers.IO`）。
  - 验收：打开系统文件保存器旋转屏幕/重建 Activity 不崩溃，大视频拷贝不阻塞 UI。
- [x] **Task 1.3｜修复 `CameraPreview` 误杀后台录像流**（对应 **专题 C** + Bug #4）
  - 改动：`CameraPreview.kt`（移除进程级 `cameraProvider.unbindAll()`，改为安全绑定或由服务统一协调预览与录像用例）。
  - 验收：后台正在录像时切回 App 前台预览及切换前后摄，后台录像不会中断。
- [x] **Task 1.4｜实现相机被外部抢占告警与释放后自动重连恢复**（对应 **专题 C**）
  - 改动：`VideoRecorderService.kt`、`RecorderNotificationHelper.kt`（监听 `VideoRecordEvent.Finalize.hasError()`、`cameraInfo.cameraState` 与系统 `CameraManager.AvailabilityCallback`）。
  - 验收：录像中途打开系统相机时，立刻保护当前分片并弹出/更新占用警示通知；关闭系统相机释放硬件后，Alibi 自动重建会话恢复录像并发送恢复通知，后续分片不再黑屏。
- [x] **Task 1.5｜修复音频/视频切分片竞态与停止阶段异常**（对应 **专题 A** + Bug #2、#3）
  - 改动：`AudioRecorderService.kt`（调整旧 `MediaRecorder` 释放与音频设备切换时序，减少硬件抢占失败与切缝间隙）、`VideoRecorderService.kt`（安全管理 `_videoFinalizerListener` 与分段 `Finalize` 状态机，避免 `lateinit` 异常或 20s 死等）。
  - 验收：长时间连续切分片及快速启停不再报设备占用或超时异常，接缝稳定。
- [x] **Task 1.6｜修复循环分片清理边界与锁定释放逻辑**（对应 **专题 A** + Bug #8）
  - 改动：`IntervalRecorderService.kt`（将 `0..earliestCounter` 修正为精确半开区间并补全 `unlockFiles` 判空保护）。
  - 验收：保留窗口大小与预期片数完全一致，保存期间不误删正被拼接的分片。
- [x] **Task 1.7｜修复生物识别重试中断与伪装通知启动露馅**（对应 Bug #7、#11）
  - 改动：`AppLockHelper.kt`（移除 `onAuthenticationFailed()` 中的 `deferred.complete(false)`）、`RecorderNotificationHelper.kt`（`buildStartingNotification()` 读取伪装 `details`）。
  - 验收：指纹识别单次未通过可继续重试；伪装模式下启动服务瞬间不再闪现“正在录音/录像”。
- [x] **Task 1.8｜修复多语言字符串占位符阻塞 Release 构建问题**（对应 Bug #13）
  - 改动：`app/src/main/res/values*/strings.xml`（多参数 `%s` 统一替换为 `%1$s`、`%2$s`）。
  - 验收：`.\gradlew.bat lintRelease` / `assembleRelease` 不再因格式化问题报错。

---

### Phase 2：存储解耦、默认导出与后台保活（高优先级 · P1）
> **目标**：先理顺“私有缓冲 + 默认导出”的存储主干，再扫清权限/空间估算/ROM 保活障碍，为新功能铺平道路。

- [x] **Task 2.1｜解耦“私有目录环形缓冲”与“设置页默认导出位置”**（对应 **专题 A + 专题 D**）
  - 改动：`AppSettings.kt`、`SaveFolderTile.kt`、`BatchesFolder.kt`、`RecorderEventsHandler.kt`（临时切片默认统一写入应用私有高速目录；设置页新增“默认导出位置”：`每次询问` / `系统媒体库` / `SAF 固定目录`，支持静默自动归档、Snackbar 打开目录快捷跳转及授权失效降级弹窗；`SaveFolderTile` 补全 `RECORDER_INTERNAL_SELECTED_VALUE` 判断）。
  - 验收：系统相册/公共目录不再残留临时切片或 `IS_PENDING` 碎片；设好默认导出位置后，结束录制点击保存可直接静默导出到目标文件夹，不再每次弹窗。
- [x] **Task 2.2｜修复空间估算、权限检查与 MediaStore SQL 安全性**（对应 Bug #6、#9、#10）
  - 改动：`BatchesFolder.kt`（修复 `BatchType.MEDIA` 畸形 URI 路径拼接与音频 350 MiB/min 误报、改为动态按码率区分音视频估算；恢复 `canAccessFolder` 真实可读写校验；MediaStore 查询/删除全部改用 `?` 参数绑定与空集合防呆）。
  - 验收：纯音频录制不再误报空间不足；外部目录权限被撤销时能准确感知提示。
- [x] **Task 2.3｜补全后台保活与国产 ROM / HyperOS 4 策略引导**（对应 Bug #12）
  - 改动：`RecorderService.kt`、`AndroidManifest.xml`、设置/引导页（按录制生命周期管理 `PARTIAL_WAKE_LOCK`；增加电池优化白名单与自启动引导入口；补充 Android 12+ `BLUETOOTH_CONNECT` 运行时权限申请）。
  - 验收：小米 HyperOS 4 熄屏长时间挂后台录制，定时器与切片不掉线；蓝牙麦克风正常识别切换。
- [x] **Task 2.4｜清理编译警告、废弃 API 与反模式刷新 Hack**（对应 Bug #14、#15）
  - 改动：`force-update.kt` & `EditNotificationInput.kt`（用协程 `delay(1000L)` 替代 `0.99f/1f` alpha 闪烁重绘，绑定未使用回调参数）；清理 `BaseRecorderModel` 泛型强转、`LocalLifecycleOwner`、`ClickableText`、`Theme.kt` `enableEdgeToEdge()`、`microphone-info.kt` `buildSet` 等警告。
  - 验收：全项目 Kotlin 编译警告清零（或降至极低合理水平），`EditNotificationInput` 预览交互完整。
- [x] **Task 2.5｜补全核心逻辑单元测试**
  - 改动：`app/src/test`（覆盖分片淘汰区间计算、文件名格式、`AppSettings` 序列化兼容、存储估算与默认导出路径策略）。
  - 验收：`.\gradlew.bat testDebugUnitTest` 核心用例全部通过。

---

### Phase 3：4K 60fps 解锁与旗舰硬件能力适配（中优先级 · P1/P2）
> **目标**：针对 **小米 17 Pro（HyperOS 4）** 等旗舰设备，彻底打通硬件能力探测与高规格录制通路。

- [x] **Task 3.1｜优化设置页视频规格 UI 并接入硬件能力实时探测**（对应 **专题 B**）
  - 改动：`SettingsScreen.kt`、`VideoRecorderQualityTile.kt`、`VideoRecorderFrameRateTile.kt`、`camera-info.kt`（将常用清晰度与帧率从隐藏折叠中提升或更易发现；分辨率标注具体参数如 `4K (2160p)` / `1080p` / `720p`；实时查询并展示当前手机前后摄在 CameraX `VideoCapabilities` 与 Camera2 `StreamConfigurationMap` 下真实支持的分辨率和 FPS 范围）。
  - 验收：设置页可直观看到手机支持与受限的真实分辨率/帧率组合。
- [x] **Task 3.2｜智能 FPS 范围匹配与 `FallbackStrategy` 降级提示**（对应 **专题 B**）
  - 改动：`VideoRecorderService.kt`、`AppSettings.kt`（动态匹配设备支持的 `[60, 60]` 或 `[30, 60]` 范围取代硬写 `Range(60, 60)`；绑定失败时安全回退并提示实际生效参数）。
  - 验收：不再因写死 `[60, 60]` 导致录像启动失败或静默降频无感知。
- [x] **Task 3.3｜解锁 4K 60fps 高规通道与真实分片时长进度**（对应 **专题 A + 专题 B**）
  - 改动：`VideoRecorderService.kt`、`BatchesFolder.kt`（若小米 17 Pro / HyperOS 4 实测 CameraX `Quality.UHD` 受限但 Camera2 支持 `3840x2160 @ 60fps`，则增加 Camera2/`Camera2Interop` 高规录制通路并匹配 40~80+ Mbps 码率；同时记录每个分片的真实时长，修正合并进度条估算偏差）。
  - 验收：在小米 17 Pro 真机实测成功输出 4K 60fps 分片并无损合并，进度条与实际导出时长吻合。

---

### Phase 4：高价值功能扩展与深度瘦身（产品增强 · P2）
> **目标**：提升紧急留存效率、补充内置管理体验，并将安装包体积压至极致。

- [x] **Task 4.1｜快捷触发与紧急保存**
  - 内容：通知栏新增“立即保存”与“打标保护”按钮（伪装通知模式下自动隐藏以防露馅）；增加桌面快捷方式（`res/xml/shortcuts.xml`：录音/录像/立即保存/历史库）与下拉控制中心磁贴（`AlibiQuickTileService`）一键启停或保存；支持前台双击音量下键打标保护。
- [x] **Task 4.2｜自定义时长裁剪导出与关键时刻打标（Bookmark）**
  - 内容：保存前可选“全部 / 最近 1 / 5 / 10 / 30 分钟 / 仅已打标 / 自定义起止分片滑块”（`SegmentExportFilter.kt` + 升级 `SaveCurrentNowModal.kt`）；录制中支持一键打标锁定关键片段防止被循环覆盖（`IntervalRecorderService.kt`）。
- [x] **Task 4.3｜应用内导出历史记录库与内置播放器**
  - 内容：新增 `ExportHistoryStore.kt`、`HistoryScreen.kt`、`InternalMediaPlayerDialog.kt`，支持全部/音频/视频筛选、空间统计、Media3 ExoPlayer 内置回放（含进度拖动与 1x/1.5x/2x 倍速）、分享、重命名、单条/批量删除与失效记录清理。
- [x] **Task 4.4｜媒体拼接层深度瘦身、硬件加速与防强杀容灾（fMP4）**（对应 **专题 A** + 架构瘦身）
  - 内容：完全移除 `ffmpeg-kit-full-gpl:8.1.9` 与 17 组冗余参数，迁移至 **原生 `MediaExtractor`+`MediaMuxer` / AAC-ADTS / AMR 无损直拼 + Jetpack `Media3 Transformer` 硬件加速兜底**；新增 `FragmentedMp4VideoEngine.kt`（基于 `Media3 FragmentedMp4Muxer`，每 1.5s 写入 `moof` fragment 索引防 `SIGKILL` 强杀丢片）。
  - 实测瘦身：`app-arm64-v8a-debug.apk` 由 **58.19 MB → 26.11 MB**（universal 由 **100.78 MB → 26.37 MB**）；Release R8 产物未压缩总计仅 **6.71 MB**（`dex` 5.32 MB + `res` 1.34 MB + `arm64-v8a .so` 0.05 MB）。
- [x] **Task 4.5｜音频无缝环形缓冲与进阶智能化扩展**
  - 内容：新增 `ZeroGapAudioEngine.kt`（`AudioRecord` + `MediaCodec` AAC-LC 零间隙原子切分片，内置可选 RMS 分贝 VAD 静音跳过）；新增 `BlackoutPrivacyOverlay.kt`（纯黑低亮度防窥遮罩，双击/长按退出）；新增低电量自动保存并安全停止规则（默认关，可选 5%/10%/15%）。注：离线语音转文字（ASR）因端侧模型体积庞大（40–150 MB）未内嵌进瘦身包，后续可按需以插件/按需下载模型方式接入。

---

> **开源协议合规提示**：原项目采用 **GPLv3** 协议（`LICENSE`），且原作者在 `app/src/main/java/app/myzel394/alibi/ui/Constants.kt`（L25-L26）中声明了保留捐赠与联系常量的要求；若未来公开发布二改版，请注意遵守 GPLv3 开源义务与原仓库署名规范。
