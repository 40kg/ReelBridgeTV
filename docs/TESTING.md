# 构建与验证

以下命令从仓库根目录执行。Android 项目使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和仓库内 Gradle 8.11.1 Wrapper。可在 Android Studio 中选择项目目录，或配置 `ANDROID_HOME` 和 `JAVA_HOME` 后使用命令行。

## Android

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。调试包包含模拟器架构，正式包面向 arm64-v8a 及 armeabi-v7a。调试签名与正式签名不同，同一台设备的覆盖安装需要使用相同签名。

构建签名版时，将 `RBT_STORE` 设为私有密钥库绝对路径，`RBT_PASSWORD` 设为密钥库和签名密钥共用的密码，密钥别名为 `reelbridge`。通过本机受保护的环境注入这些值，切勿提交密钥、密码或把它们写入构建脚本。未设置密钥库时 release 输出未签名包。

```powershell
.\gradlew.bat :app:assembleRelease
$tools = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
$apk = 'app/build/outputs/apk/release/app-release.apk'
& "$tools\apksigner.bat" verify --verbose --print-certs $apk
& "$tools\zipalign.exe" -c -P 16 4 $apk
```

Android 网络层只接受内网 IPv4 地址，连接 TCP 445 并要求 SMB 签名。验证专用账号后，从共享 `ReelBridgeTV` 读取 `index.json`。清单结构如下。

```json
{"version":1,"folders":[{"name":"电影","share":"RBT_0123456789abcdef0123456789abcdef"}]}
```

电视按需列举目录，只允许访问清单中的共享。媒体通过电视本机的回环地址交给 LibVLC 和缩略图读取器，支持范围读取和定位。凭据用 Android Keystore 保护。电视安全存储不可用时，应用提示下次重新输入密码。

## Windows

在 Windows x64 上使用 .NET 8 SDK 或兼容的更新 SDK。设置工具使用系统自带的 Windows PowerShell 5.1。独立版打包命令如下。

```powershell
dotnet publish windows/ReelBridgeSetup.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -o windows/out
dotnet run --project windows/tests/SetupChecks.csproj
pwsh -NoProfile -File windows/tests/Sharing.Tests.ps1
```

输出为 `windows/out/ReelBridgeSetup.exe`。后两条分别运行界面检查及 PowerShell 7 模拟测试。详见 [Windows 工具说明](../windows/README.md)。

## 电脑端 1.2.1 验证记录

- WPF 离屏检查通过，覆盖密码单独保存、恢复、显示和隐藏、目录打开按钮和右键菜单绑定、管理员启动参数、旧版本目录预览和过期草稿保护。测试使用临时目录，未打开用户文件夹。
- 用普通用户权限读取网络状态，确认能识别一张实体和一张虚拟网卡并存时的家庭网络候选。未读取管理员配置中的密码。
- Windows PowerShell 5.1 和 PowerShell 7 各通过同一套 159 项模拟检查。首次设置、离线草稿恢复和修改密码均验证了四位数字密码保留开头的零，三位密码会被拒绝。另覆盖网络变化后拒绝切换、共享失败时回滚、断点恢复及撤销。网络切换、用户账号、目录授权和防火墙变更均使用模拟对象。
- 电视端沿用 1.1.0。未对用户电脑启用真实共享，管理员确认和实体电视连接仍需实机验证。

## 1.1.0 安装与自更新验证

电视端通过 Android [PackageInstaller.Session](https://developer.android.com/reference/android/content/pm/PackageInstaller.Session) 提交单个 APK。电视系统负责最终验证和安装确认。更新时请使用同一签名密钥并递增 `versionCode`。正式版 1.1.0 的包名为 `tv.reelbridge`，版本号为 2，签名证书 SHA-256 指纹已与 1.0.0 核对一致。

| 范围 | 结果 |
| --- | --- |
| 构建与测试 | 27 项单元测试通过，覆盖原有功能和 APK 分类、下载、取消、断流、剩余空间、权限恢复及错误提示。Lint 为 0 错误、21 条警告。正式 APK 已通过签名和 zipalign 检查。 |
| 从共享安装 | 使用 Android TV API 30 x86 模拟器和隔离的签名 SMB 服务。选择大写扩展名 APK，在系统「安装未知应用」设置中授权，成功安装本地构建的独立示例应用。另行验证了系统终止应用后重新打开可恢复授权前的安装确认页。 |
| 自身更新 | 在独立的模拟器调试副本中使用相同调试签名，将版本号从 2 提升到 3。通过共享目录选中测试更新包、确认系统更新、检查新版本号，重新打开后自动连接成功。示例中的 1.1.1 仅用于验证升级。 |
| 异常与取消 | 验证了损坏文件、签名不符和版本过低提示。取消下载或在系统安装界面返回后，应用私有安装缓存已清理。 |

隔离测试副本连接端口为 1445。正式版连接 445，面向双 ARM 架构。尚未在实体电视上验证厂商安装限制、旧版 Android 安全设置和新版系统的安装策略。

## 1.0.0 验证记录

| 范围 | 结果 |
| --- | --- |
| Android 单元测试 | 14 项通过，覆盖播放模式、混排与自然排序、字幕转码和时间换算、路径、清单、错误提示、网络范围读取和超过 4 GiB 的偏移量。 |
| Android 构建 | 调试包和双 ARM 架构正式包构建成功。正式包的 v1、v2 签名及 zipalign 检查通过。Lint 为 0 错误、19 条警告，涉及目标版本、横屏、非电视设备兼容性、自绘视图及中文文案等。 |
| Windows 非管理员测试 | 检查管理员权限提示、自检启动参数及 WPF 离屏渲染。PowerShell 5.1 和 7 分别通过同一套 85 项模拟检查，涵盖权限、网络、保存、回滚、恢复及撤销。 |
| Android TV 模拟器 | API 30 x86 调试环境。使用本地生成的测试媒体验证目录浏览、视频预览、单个循环、倍速、内嵌字幕切换、外挂 SRT、字幕时间菜单和音频进度。 |
| 隔离的 SMB 互通 | 使用独立调试副本将连接端口改为 1445，访问宿主机回环地址上的测试服务。验证签名登录、读取清单和文件、视频接音频、重开后自动连接与播放模式记忆、错误密码提示。正式包使用 445。 |

模拟测试没有在真实电脑上开通共享，也未在实体电视上安装。模拟器无音频输出，未试听音质或实测硬件解码性能。

## 实机检查清单

在可信测试网络中使用不含私人资料的样本目录。Windows 系统设置会在管理员确认保存后生效，可从设置工具撤销。

- [ ] 在 ARM 电视或盒子上确认 APK 可安装，桌面有入口，方向键能完成全部操作，输入法可填写 IP 和大小写密码。
- [ ] 电视关机、电脑离线时设置连接密码并点「保存到本机」。重新打开工具，用「打开」及右键菜单核对两个不同磁盘上的目录，含子目录、中文文件名和同名目录。
- [ ] 电脑联网后点「保存并共享」。分别取消管理员授权和家庭网络确认，检查共享未变、草稿保留。随后允许授权并保存。检查只对所确认的网络生效，虚拟网卡和其他公用网络类型不变。
- [ ] 关闭设置工具，检查电视能逐层浏览及播放。在独立客户端用专用账号确认共享只允许读取，不能写入或删除测试文件。
- [ ] 重启电脑和电视后确认自动连接。修改专用密码，检查旧连接断开后重新登录的提示。测试电脑休眠、磁盘离线、文件夹权限继承关闭等情况。
- [ ] 放入一个可信的独立 APK，验证授权、返回、取消和安装。确认混合播放会跳过 APK。用同一密钥签署的高版本号测试包验证覆盖更新，检查原有连接与播放模式。
- [ ] 使用本机支持的不同编码、分辨率和码率样本，检查画面与声音、倍速、拖动、混播、连续循环及字幕提前和延后。记录硬件解码与软件解码差异。
- [ ] 移除单个目录，确认旧入口不再可用。全部撤销后检查媒体、其他共享和原有授权未被移除。
