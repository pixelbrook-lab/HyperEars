# HyperEars 澎湃 OS 耳机模块 · 定制版

[下载 APK](https://github.com/pixelbrook-lab/HyperEars/releases/latest) · [安装与升级](docs/installation.md) · [耳机兼容性](docs/compatibility.md) · [更新记录](CHANGELOG.md) · [English](README_EN.md)

HyperEars 让第三方蓝牙耳机在小米澎湃 OS 上使用系统连接弹窗、超级岛和融合设备中心。
耳机支持分耳电量时，卡片分别显示左耳、右耳和充电盒的电量。支持降噪的型号还能直接在弹窗里切换模式。

这个分支基于 [silverpoetry/HyperEars 5.200.0](https://github.com/silverpoetry/HyperEars/tree/v5.200.0)，
为早期 HyperOS 3 快连界面和 OPPO Enco Free4 增加开盖识别、弹窗控制和入耳后执行。首次配对、音频路由和通话仍由系统蓝牙负责。

> [!IMPORTANT]
> 需要 Android 15 或以上的 Xiaomi HyperOS、Root 和支持 API 101 或以上的 LSPosed 兼容框架。
> 本分支与上游使用相同包名 `dev.hyperears`，发布证书不同。上游版和早期本地签名版无法直接覆盖安装，也不能与本版共存。
> 换签前请记录模块设置和作用域，详见[迁移说明](docs/installation.md#5-从开发测试包迁移)。

## 5.200.0 定制版

- 在首页点耳机图标更换配色。支持的系统弹窗、超级岛和融合设备中心会使用对应的[耳机外观](docs/headset-artwork.md)。图片按款式绘制，部分系统只显示静态图。
- 在「关于 → 兼容性」按外形、品牌和功能筛选，点型号查看别名、控制能力、实测记录及贡献者。也可以直接查看[型号速查表](docs/models.md)。加载 GitHub 头像需要在设置中单独开启。
- 连接时按当前耳机判断快连占用。重连后忽略旧通道的数据，厂商应用接管时停止待发命令。框架同步失败时保存本地修改，恢复后再同步。
- 界面支持简体中文、繁体中文、英语、日语和韩语。切换「开盖近场弹窗」和「第三方控制器桥接」无需更换主题。

**升级说明**  本仓库的 custom.5 和 custom.6 可同签名覆盖安装。安装后核对蓝牙权限、自启动、模块设置和作用域，再重新加载蓝牙、蓝牙扩展及 MiLink。应用内更新只检查本仓库的正式发布，预发布版请从 [Releases](https://github.com/pixelbrook-lab/HyperEars/releases) 手动下载。

## 定制功能

| 功能 | 工作方式 |
| --- | --- |
| 早期 HyperOS 3 | 兼容部分仍使用旧版快连界面的 Android 16 蓝牙扩展，预加载快连插件。宿主接口不匹配时停用相应展示能力。 |
| 开盖与回连 | 亮屏解锁后匹配已配对耳机。Free4 还可根据同一地址静默后连续出现的近距离广播提前显示弹窗，电量在连接后刷新。 |
| 已连接时再次开盖 | OPPO Enco Free4 支持单耳佩戴时再开盖。检测到另一只耳机从盒内隐藏状态恢复后显示弹窗，单纯取下或放回耳机不会触发。 |
| 弹窗切换模式 | 支持降噪、关闭、通透。耳机明确支持抗风噪时增加对应按钮。Free4 还在盒内时可以先选模式。按钮上的省略号表示等待确认，佩戴后才下发，最多保留最后一次选择 25 秒。 |
| 第三方控制器 | 可让控制应用上报电量和模式，接收控制指令。默认关闭，接入方式见[控制器接口](docs/controller-bridge.md)。 |

开盖时间取决于耳机何时发出可识别的信号、系统何时完成连接以及快连插件是否就绪。
Free4 的提前提示要求精确匹配配对地址，静默至少 3.5 秒后收到两条独立的近场广播。信号不足、持续广播或使用随机地址时，可能要等到连接后才会显示。模块不会根据同名、品牌或信号强弱猜测归属。
耳机只提供整机电量时，弹窗只显示一个读数。EQ、手势和固件更新请在厂商应用中设置。

## 安装和设置

1. 先在系统蓝牙里配对耳机，确认能正常播放声音。下载本仓库 Release 的 APK 和同名 `.sha256`，按[签名说明](docs/release-signing.md)校验。
2. 在框架里启用 HyperEars，勾选下表的作用域。重新加载对应进程，蓝牙会短暂断开。使用临时 Root 时先确认重启的影响。
3. 打开 HyperEars，在主页检查蓝牙和 MiLink 回执。需要在应用内也看到降噪按钮时，把「连接时显示」设为「仅弹窗」。
4. 打开「开盖近场弹窗」即可使用提前展示。这个选项默认开启，亮屏扫描会增加耗电，按需关闭。电量通知可单独开启。

| 框架作用域 | 何时需要 |
| --- | --- |
| `com.android.bluetooth` | 必选，处理耳机连接、协议和状态 |
| `com.milink.service` | 必选，接入融合设备中心 |
| `com.xiaomi.bluetooth` | 使用原生弹窗、超级岛或耳机电量通知时勾选 |
| [厂商控制应用](docs/control-apps.md) | 使用「运行时退避」时，勾选实际安装的控制应用 |

默认的「智能」模式在桌面显示弹窗，在应用内使用超级岛。仅开启前两项作用域时不提供原生弹窗。
无需勾选系统设置、System UI 或所有应用。

## 兼容性和反馈

上游的[机型列表](docs/compatibility.md)分别标注实机验证、协议参考和标准回退。每款耳机能显示什么，取决于实际收到的协议数据。
本分支重点适配小米 17 Pro 早期 HyperOS 3 和 OPPO Enco Free4。此前在 custom.6 真机测试中，这副耳机在盒内会拒绝模式切换，两只耳机戴好后可正常切换通透和降噪。
custom.7 的旧快连动画、开盖和降噪仍需同机复验。各版本的验证范围见 [Releases](https://github.com/pixelbrook-lab/HyperEars/releases)。ROM、耳机固件或蓝牙扩展更新后需要重新确认，长期扫描耗电仍待测量。

遇到漏弹时，先检查系统快连开关、`com.xiaomi.bluetooth` 作用域和「连接时显示」。
反馈时请写明手机型号、系统版本、耳机型号，以及当时是首次连接还是保持连接后重新开盖。
按[排查说明](docs/troubleshooting.md)去除蓝牙地址、账号和配对信息后，提交到[本分支 Issues](https://github.com/pixelbrook-lab/HyperEars/issues)。

## 从源码构建

使用 JDK 21 和 Android SDK Platform 37.2。在 Windows 上执行以下命令。

```powershell
.\gradlew.bat --no-daemon testDebugUnitTest :protocol-test:assembleDebug :system-module:lintRelease :system-module:assembleRelease
```

`protocol` 负责解析协议帧，`integration` 负责设备识别和能力确认，`system-module` 负责系统接入、弹窗和设置。
`protocol-test` 是独立调试工具。没有配置[签名变量](docs/release-signing.md)时，Release 构建生成未签名 APK。

[隐私说明](PRIVACY.md) · [贡献指南](CONTRIBUTING.md) · [项目范围](docs/project-scope.md) · [原生展示设计](docs/native-headset-integration-design.md)

## 许可与致谢

本分支保留上游源码、作者记录和许可声明，由 pixelbrook-lab 独立维护和签名。

HyperEars 以 [GNU GPL-3.0-only](LICENSE) 发布。协议研究参考了
[1812z/OppoPods](https://github.com/1812z/OppoPods)、
[DOHEX/HyperRose](https://github.com/DOHEX/HyperRose)、
[Art-Chen/HyperPods](https://github.com/Art-Chen/HyperPods)、
[ZaeXT/NiceHCK_Controller](https://github.com/ZaeXT/NiceHCK_Controller)、
[Plutoberth/SonyHeadphonesClient](https://github.com/Plutoberth/SonyHeadphonesClient)、
[SouthautumnYa/QCYpods](https://github.com/SouthautumnYa/QCYpods)、
[Star-ZER0/Pods-Protocol-Reverse-Engineering](https://github.com/Star-ZER0/Pods-Protocol-Reverse-Engineering)、
[MelianMiko/OpenFreebuds](https://github.com/MelianMiko/OpenFreebuds)
和 [moculll/ScrewVivoTWS](https://github.com/moculll/ScrewVivoTWS)，上游文档保留了各机型的验证记录。具体来源及许可说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

商标和产品名称仅用于兼容性描述，归各自权利人所有。

QCY 协议资料入口与 `QYCC50S` 设备标识由
[@998-998](https://github.com/998-998) 在
[PR #21](https://github.com/silverpoetry/HyperEars/pull/21) 中提供。
