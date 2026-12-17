# ClassMicRecorder（课堂拾音）

ClassMicRecorder是一套针对大教室远场授课场景开发的双轨降噪录音与离线转录工具。项目包含面向Sony Xperia 1 IV与Samsung Galaxy Tab S10+（均运行Android 17）优化的Android应用、面向iPhone 17 Pro优化的iOS应用、GitHub Actions云端构建流水线，以及面向RTX 4090显卡的电脑端离线增强与Whisper转录套件。

## 为什么采用双轨录音设计

在大教室中后排录音时，讲台声源距离远，空调低频轰鸣和邻座翻书声会同时进入麦克风。单一录音处理流程难以兼顾两种需求：如果为了听感直接做强降噪，远处老师微弱的起音和辅音容易被噪声门切碎，进而导致语音识别漏转；如果不做任何处理，低频底噪又会直接触发语音活动检测（VAD）误判，让回听和转录都受影响。

因此应用在录制时同步输出两条声道职责分离的文件：

- **主轨（转录高保真轨 `*_asr_raw.wav`）**：只施加二阶Butterworth高通滤波（默认100 Hz，平板贴桌防震可选140 Hz）与平滑防削波限幅（幅度超过0.9时使用双曲正切过渡），不加任何噪声门。它滤除了空调、桌面共振和手写笔敲击等低频干扰，同时完整保留远处人声细节，专门交给Whisper large-v3识别。
- **辅轨（清晰回听轨 `*_clean_listen.wav` 或 `.m4a`）**：施加120 Hz二阶Butterworth高通滤波、人声清晰化双段均衡（2,200 Hz提升2.5 dB与6,500 Hz衰减3.0 dB抑制翻书沙沙声）、512点汉宁窗50%重叠相加自适应维纳谱减（保留最低增益地板0.18，防止切碎远场语音），并经目标-18 dBFS的动态响度平衡与-1 dBFS限幅输出，供戴耳机直接回听。

## 三台设备通用配置对照

不同教室座位与携带设备下的核心录音参数建议见下表：

| 设备与使用场景 | 推荐音频源或会话模式 | 高通与降噪设置 | 指向性与摆放方式 |
|---|---|---|---|
| Sony Xperia 1 IV（Android 17，单手持握或立放桌面） | 音频源首选`CAMCORDER`（远场定向高增益），前排嘈杂环境可选`VOICE_RECOGNITION` | 主轨高通选`100 Hz 标准`，录制模式选`双轨同步`，辅轨降噪选`标准` | 指向性选`朝向讲台`，手机顶部或主麦克风一侧对准讲台方向 |
| Samsung Galaxy Tab S10+（Android 17，平放课桌并配合Samsung Notes分屏记笔记） | 音频源首选`CAMCORDER`，系统会自动应用`Galaxy Tab S10+ 贴桌预设` | 主轨高通选`140 Hz 贴桌抗震`（抑制手写笔敲击和桌面共振），录制模式选`双轨同步` | 指向性选`朝向讲台`，建议配合Samsung Notes开启左右分屏或悬浮小窗录音 |
| iPhone 17 Pro（大教室中后排或最后一排） | 会话模式首选`measurement`（关闭系统语音压缩与回声消除），极弱声场可选`videoRecording` | 主轨为100 Hz高通无损WAV，辅轨可选WAV或M4A，降噪强度选`标准` | 麦克风选`后置麦 (对准讲台)`，波束指向选`心形指向 (Cardioid)`，将手机背面朝向讲台 |

## 获取安装包与GitHub Actions自动构建

你不需要在本地电脑安装Android Studio或macOS与Xcode。直接访问本仓库的`Releases`页面即可下载最新构建好的`.apk`与`.ipa`安装包；如果需要自行修改并重新编译，把代码推送到GitHub仓库后，云端服务器会自动编译出Android的`.apk`和iOS的未签名`.ipa`。

**（1）推送代码至GitHub仓库**

在GitHub新建一个空白仓库（公开或私有均可），例如命名为`ClassMicRecorder`（创建时不要勾选添加README或`.gitignore`）。随后在本地`ClassMicRecorder`根目录打开PowerShell，依次执行以下命令将代码推送到`main`分支：

```powershell
git init
git add .
git commit -m "init ClassMicRecorder"
git branch -M main
git remote add origin https://github.com/<你的GitHub用户名>/ClassMicRecorder.git
git push -u origin main
```

**（2）触发云端编译与下载产物**

推送完成后，打开GitHub仓库顶部的`Actions`标签页，可以看到`Build ClassMicRecorder`工作流正在自动运行。如果需要手动重新编译或只编译其中一端，可以点击左侧的`Build ClassMicRecorder`，点击右侧的`Run workflow`，在下拉选项中选择`both`、`android`或`ios`后启动。

工作流通常在5～10分钟内完成，包括单元测试、Android安装包编译、iOS模拟器测试、iOS真机无签名打包以及`desktop-asr`单元测试。构建成功后点进该次运行记录，在页面底部的`Artifacts`区域下载两个压缩包：

- `ClassMicRecorder-android-apk`：内含`ClassMicRecorder-debug.apk`和`ClassMicRecorder-release-signed.apk`。
- `ClassMicRecorder-ios-ipa`：内含`ClassMicRecorder-unsigned.ipa`。

## Sony Xperia 1 IV与Samsung Galaxy Tab S10+安装与设置

Android端采用`minSdk = 34`与`compileSdk = targetSdk = 35`编译，Sony Xperia 1 IV与Samsung Galaxy Tab S10+（均运行Android 17）共用同一个安装包。

**（1）安装APK**

将`ClassMicRecorder-android-apk.zip`解压后，把`ClassMicRecorder-release-signed.apk`复制到手机或平板本地存储。在文件管理器中点击该安装包，根据系统提示开启“允许来自此来源的应用”权限即可完成安装（如以前安装过签名不同的测试版本，请先卸载旧版本再安装）。

**（2）大屏双栏与分屏工作方式（Galaxy Tab S10+）**

应用界面根据窗口宽度自动切换布局，在分屏、悬浮小窗或横竖屏切换时均不会中断前台录音：

- 当窗口宽度达到或超过720 dp（Galaxy Tab S10+全屏横屏或大窗状态）时，界面自动展示双栏工作台：左侧为实时录音控制、波形图与主辅轨电平表，右侧同屏展示历史双轨录音列表并支持直接对比试听。
- 当窗口宽度小于720 dp（Sony Xperia 1 IV竖屏，或Galaxy Tab S10+与Samsung Notes左右分屏的窄窗状态）时，界面自动切换为紧凑单栏布局，方便边手写笔记边查看录音状态。

**（3）设备预设、高通抗震与指向性设置**

- **硬件预设**：应用会根据系统型号自动识别并启用`Xperia 1 IV 远场预设`或`Galaxy Tab S10+ 贴桌预设`，你也可以在顶部设置区一键切换。
- **音频源与采样率**：音频源推荐`CAMCORDER 远场定向`；需要完整原始声场时可选`UNPROCESSED 原始未处理`，前排较吵教室可选`VOICE_RECOGNITION 语音预设`。采样率默认为`48 kHz 高保真`，连堂课超过两小时需节省空间时可选`16 kHz 轻量`（两小时单轨约230 MB）。
- **主轨高通抗震**：在Sony Xperia 1 IV上建议使用`100 Hz 标准`。在Galaxy Tab S10+平放课桌并用S Pen手写记笔记时，建议开启`140 Hz 贴桌抗震`，该档位可压低手写笔敲击和桌面低频共振，同时保留讲台远处人声。
- **麦克风指向与录制模式**：支持`系统默认`、`朝向讲台`与`朝向自己`三种指向性，课堂录音建议选择`朝向讲台`；录制模式保持默认的`双轨同步`，辅轨降噪强度默认使用`标准`。

**（4）后台防中断与文件导出**

首次启动请授予麦克风录音权限和通知栏显示权限。在Sony或Samsung系统设置中打开“应用 → 课堂拾音 → 电池”，将电池策略设置为“不受限制”，防止熄屏或切换多任务时系统挂起前台服务。录音文件默认保存在应用外部专属目录`Music/ClassMic/`下，可在应用内“历史录音”页切换试听干声轨与降噪轨，或点击分享按钮直接上传至Google Drive。

## iPhone 17 Pro软件源自动更新与侧载安装

项目已配置兼容SideStore、AltStore、Feather与ESign的标准软件源（AltSource）。添加软件源后，首次安装和后续版本更新都无需再将`.ipa`文件复制到手机，直接在手机客户端内点击安装或更新即可。

**（1）通过软件源订阅与自动更新（推荐，免拷文件）**

- **手机端一键添加网页**：在iPhone上用Safari打开 https://missionspinning.github.io/ClassMicRecorder/ ，点击页面上的`一键添加到 SideStore`、`一键添加到 AltStore`或`一键添加到 Feather`按钮即可直接完成订阅。
- **主力软件源链接（GitHub Pages）**：`https://missionspinning.github.io/ClassMicRecorder/source.json`
- **备用软件源链接（GitHub Raw）**：`https://raw.githubusercontent.com/missionspinning/ClassMicRecorder/main/altstore-source.json`
- **发布新版本自动推更**：后续修改代码后，只需推送`v*`版本标签（例如`git tag v1.0.1`并执行`git push --tags`），GitHub Actions会自动将新版本号编译进`.ipa`、创建Release并同步更新上述两个软件源链接。手机打开SideStore或AltStore刷新后即可直接更新。

**（2）首次在Windows上配置侧载客户端或手动签名**

- **方式A（使用SideStore或AltStore配合软件源）**：在Windows上通过AltServer安装好SideStore（或AltStore）后，按上方步骤添加软件源即可直接在手机端拉取安装`课堂拾音`。如果使用SideStore并配置好本地Wi-Fi与StosVPN，每7天的免费个人证书续签也可直接在手机端无线完成，无需连接电脑。
- **方式B（使用Sideloadly手动安装单次IPA）**：若不使用软件源客户端，可在Windows电脑安装Sideloadly以及Apple官方iTunes（或Apple Devices），用USB数据线连接iPhone 17 Pro并点击“信任此电脑”，将`ClassMicRecorder-unsigned.ipa`拖入Sideloadly输入Apple ID签名安装。

首次安装完成后，打开iPhone“设置 → 通用 → VPN与设备管理”，在开发者App列表中找到你的Apple ID并点击“信任”。使用免费个人Apple ID签名的应用有效期为7天，续签或通过软件源更新版本均不会影响应用内已保存的课堂录音文件。

**（3）推荐录音设置**

- **音频会话模式**：首选`measurement`（关闭系统自带语音压缩与通话回声消除，最忠实还原讲台声音）。坐在教室最后一排且讲台声音非常微弱时，可尝试切换为`videoRecording`启用远场增益曲线。
- **麦克风与波束指向**：麦克风方向选择`后置麦 (对准讲台)`，录制时将手机背面主摄区域朝向讲台；波束指向模式选择`心形指向 (Cardioid)`，重点拾取前方讲台声音并抑制后排翻书声。
- **采样率与封装格式**：采样率默认48,000 Hz，主轨默认保存为无损WAV以保证断电安全，辅轨可根据需要选择WAV或更省空间的M4A。

**（4）通过系统“文件”应用导出到Google Drive**

iOS端已配置文档共享与原地打开权限，录音保存在应用文档目录中。打开iPhone系统的“文件”应用，进入“浏览 → 我的iPhone → 课堂拾音”，即可看到按课程名与时间命名的双轨文件。只要手机上已安装Google Drive应用并在“文件”应用的“浏览”位置中开启了Google Drive，长按录音文件或批量选中后通过分享菜单，就能直接保存到云端文件夹。你也可以在应用内的“录音库”页面使用系统分享按钮直接导出。

## 电脑端RTX 4090离线增强与转录

`desktop-asr/`套件基于Python 3.12、`uv`、`numpy`、`scipy`、PyAV（`av`）和`faster-whisper`构建，默认直接加载本地缓存的`Systran/faster-whisper-large-v3`（CUDA FP16），并针对远场低音量录音加入了防VAD漏检和静音幻觉清洗功能。

**（1）同步Python环境**

```powershell
cd ClassMicRecorder\desktop-asr
uv sync --python 3.12 --extra dev
```

**（2）常用命令示例**

单独对录音做离线增强并生成16 kHz单声道试听WAV（默认120 Hz四阶零相位高通、MMSE-STSA自适应谱减与响度压缩归一化）：

```powershell
uv run python audio_enhance.py "D:\Recordings\lecture_asr_raw.wav" -o "D:\Recordings\lecture_enhanced.wav"
```

对单个录音文件执行默认预处理并使用RTX 4090转录（默认仅做120 Hz高通与响度平衡，保留增强音频以供核对）：

```powershell
uv run python transcribe_lecture.py "D:\Recordings\lecture_asr_raw.wav" --prompt optimization --keep-enhanced
```

针对极端强稳态空调噪声录音，手动开启转录前离线谱减（`--asr-denoise`）：

```powershell
uv run python transcribe_lecture.py "D:\Recordings\noisy_lecture.m4a" --asr-denoise --cutoff 120 --gain-floor 0.20
```

批量转录整个文件夹内的课堂录音（开启3路GPU并发进程，自动跳过已完成文件与同场次辅轨）：

```powershell
uv run python transcribe_lecture.py "D:\Recordings\OptCourse" --workers 3 --skip-existing --prompt optimization
```

针对极低音量历史录音手动关闭VAD全段转录：

```powershell
uv run python transcribe_lecture.py "D:\Recordings\old_lecture.m4a" --vad-mode off --prompt general_sjtu
```

**（3）防漏检机制与输出文件说明**

为了避免谱减在常规录音中改变远场微弱辅音，转录命令默认仅对输入音频执行120 Hz零相位高通滤波与温和响度平衡，不默认开启谱减（需要时可通过`--asr-denoise`启用）。

程序默认使用`--vad-mode auto`模式：第一遍先开启VAD（`min_silence_duration_ms=500`、`speech_pad_ms=300`且关闭跨段上下文依赖以防复读）试转；如果检测到有效语速低于1.5字/秒或存在超过180秒的异常静音断层，程序会自动降级关闭VAD，并配合`no_speech_threshold=0.85`、`condition_on_previous_text=False`与`repetition_penalty=1.08`重新转录一次。同时，内置清洗器会自动过滤Whisper常见的静音字幕幻觉（例如“请不吝点赞”“订阅 转发”“李宗盛”“法定人數不足”“響鐘”“中文字幕志愿者”等），并将被过滤的原始段落与时间戳写入`.json`的`filtered_hallucinations`字段供核查。

每个音频转录完成后会在输出目录生成三份文件：带`[MM:SS]`或`[HH:MM:SS]`时间戳的纯文本实录`.txt`、包含精确时长与统计元数据的`.json`，以及包含源文件信息卡和可折叠时间轴实录的`_obsidian_draft.md`笔记骨架。
