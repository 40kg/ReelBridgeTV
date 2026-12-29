# 主要第三方组件

此处列出构建时使用的主要项目和版本。各组件的源码、声明、许可文本和对应版本信息见上游项目及发布包。

| 组件 | 用途 |
| --- | --- |
| [VideoLAN LibVLC Android 3.7.8](https://code.videolan.org/videolan/libvlcjni) · [发行元数据](https://repo.maven.apache.org/maven2/org/videolan/android/libvlc-all/3.7.8/libvlc-all-3.7.8.pom) | 媒体播放、轨道切换、速度与字幕时间控制。Android 绑定的发布元数据列出 LGPL 2.1。 |
| [SMBJ 0.15.0](https://github.com/hierynomus/smbj) · [asn-one 0.6.0](https://github.com/hierynomus/asn-one) | SMB 访问与协议处理，发布元数据列出 Apache 2.0。 |
| [Bouncy Castle 1.85.2](https://www.bouncycastle.org/) · [MBassador 1.3.2](https://github.com/bennidi/mbassador) · [SLF4J 2.0.18](https://www.slf4j.org/) | 由 SMB 客户端使用的依赖和空日志实现。 |
| [Kotlin 2.1.20](https://github.com/JetBrains/kotlin) · [AndroidX](https://developer.android.com/jetpack/androidx) · [desugar_jdk_libs 2.1.5](https://github.com/google/desugar_jdk_libs) | 电视端运行库及低版本 Android 兼容支持。 |
| [Gradle 8.11.1](https://github.com/gradle/gradle/tree/v8.11.1) · [Android Gradle Plugin 8.9.2](https://developer.android.com/build/releases/past-releases/agp-8-9-0-release-notes) | Android 构建工具与仓库中的 Gradle Wrapper。 |
| [.NET 8](https://github.com/dotnet/runtime/tree/release/8.0) · [WPF](https://github.com/dotnet/wpf/tree/release/8.0) | Windows 设置工具和自包含桌面运行时。 |

完整的 Android 运行时依赖树可用 `.\gradlew.bat :app:dependencies --configuration releaseRuntimeClasspath` 查看。Windows 的运行时版本及组件可在构建后生成的 `windows/obj/project.assets.json` 中检查。发布二进制包时，请核对各依赖及其原生组件随附的许可和声明。
