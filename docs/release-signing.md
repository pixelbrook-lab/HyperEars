# 发布签名与产物校验

[pixelbrook-lab/HyperEars](https://github.com/pixelbrook-lab/HyperEars/releases/latest) 从 `v4.1.0-custom.5` 开始使用独立的公开版证书。
应用包名为 `dev.hyperears`，签名主体为 `CN=HyperEars Public Release, O=pixelbrook-lab`。

本分支公开版证书的 SHA-256 指纹如下。

```text
1cd14de0be0345df8d54b0c1bda3562c4328cbd7b229729ead524714be921ea4
```

## 校验下载

请下载同一条 Release 中的 APK 和同名 `.sha256` 文件。使用 Android SDK Build Tools 校验签名，使用 PowerShell 比对文件摘要。

```powershell
$apk = '.\HyperEars-v5.200.0-custom.7.apk'
apksigner verify --verbose --print-certs $apk
Get-FileHash -Algorithm SHA256 -LiteralPath $apk
Get-Content -LiteralPath "$apk.sha256"
```

`Signer #1 certificate SHA-256 digest` 应与本页指纹一致。文件摘要随版本变化，应与下载的 `.sha256` 一致。
两个摘要对应的对象不同。文件、证书或包名有一项不符时停止安装。

## Windows 安装脚本

在源码根目录运行 [install-release.ps1](../tools/install-release.ps1)。需要 JDK 21、Android SDK Build Tools 和新版本的 Platform Tools。
设置 `ANDROID_HOME` 或通过 `-BuildTools` 指定含有 `apksigner.bat` 和 `aapt2.exe` 的目录。
命令中的 APK 路径按实际位置调整。

```powershell
$apk = '.\HyperEars-v5.200.0-custom.7.apk'
.\tools\install-release.ps1 -ApkPath $apk -VerifyOnly
adb devices
.\tools\install-release.ps1 -ApkPath $apk -Serial '目标设备序列号'
```

`-VerifyOnly` 全程离线。安装时必须指定设备，必要时用 `-AdbPath` 指定 adb。
脚本执行 `install -r --no-incremental` 后核对版本号。签名冲突时直接停止。
脚本不会自动卸载、改写偏好、切换蓝牙、授予权限或重启手机。

上游 [silverpoetry/HyperEars](https://github.com/silverpoetry/HyperEars) 及早期本地签名包与本分支不通签。
换签请先阅读[迁移说明](installation.md#5-从开发测试包迁移)。

## 自行构建

默认构建生成未签名 Release APK。使用自己的证书时，在本机为构建进程配置以下四个环境变量。

- `HYPEREARS_KEYSTORE_PATH` 指向密钥库文件。
- `HYPEREARS_KEYSTORE_PASSWORD` 用于打开密钥库。
- `HYPEREARS_KEY_ALIAS` 指定签名条目。
- `HYPEREARS_KEY_PASSWORD` 用于访问对应私钥。

本分支在本机签名，已停用上游两个依赖签名密钥的工作流。私钥和口令不进入仓库或发布附件。自签版本后续升级须沿用自己的签名。Windows 安装脚本只接受本分支公开版证书。

## 本地构建与归档收尾

完成[构建与测试](../CONTRIBUTING.md#开发环境)后，按任务单独收尾。以下命令使用 Python 3.11
或更新版本，默认只预览。在确认构建、签名和实测记录已保存后再加 `--apply`。

每次任务用一个新目录，例如 `.analysis/runs/2026-12-29-headset/`。先退出占用文件的工具。

| 子目录 | 放什么 | 收尾时如何处理 |
| --- | --- | --- |
| `scratch` | 临时解包、可再生成的日志、重复下载和对照输出 | 确认用途后移除 |
| `cold` | 不再使用的原始抓包、实机证据及来源说明 | 在私有归档盘保存并逐文件解压校验后移除本地副本 |
| `active` | 在查问题、回归样本、未通过复核的签名包 | 保留到问题结束 |

将来源、设备和宿主版本、测试提交、复现步骤及结论写入同批次的 `cold/README.md`。
原始隐私材料只存放在受控的本机和私有备份盘。不要把密钥、凭据、源码工作树、未提交修改、
增量编译缓存或仍有依赖的工具放进 `scratch` 或 `cold`。用途待确认的文件留在原处。

在本机设置 `HYPEREARS_ARCHIVE_ROOT` 指向仓库外已有的私有备份目录，也可以传入
`--archive-root`。有冷数据时，备份盘不可用、同名备份内容不一致或校验失败均保留原件。

```powershell
python -B tools/closeout.py finish 2026-12-29-headset
python -B tools/closeout.py finish 2026-12-29-headset --apply
$archive = Join-Path $env:HYPEREARS_ARCHIVE_ROOT '2026-12-29/headset.zip'
python -B tools/closeout.py verify $archive
python -B tools/closeout.py restore $archive .analysis/restored-headset
```

每个压缩包内的清单记录源提交、相对路径、大小与 SHA-256。恢复命令要求目标目录尚不存在，
写入后再次核对文件。重复执行空批次不会删除其他任务的产物。

本分支只在 GitHub 发布。把从发布页下载的 APK 与同名校验文件放入
`.analysis/release-5.200.0-custom.7/github/`，核对签名、包名、版本、Git 标签和摘要。
使用本机 Android SDK 的实际 Build Tools 目录。以下命令只做检查。

```powershell
$tools = Join-Path $env:ANDROID_SDK_ROOT 'build-tools/37.0.0'
python -B tools/closeout.py release 5.200.0-custom.7 --build-tools $tools
```

保留已验证的正式版和未解决问题需要的复测包。签名材料、口令和设备记录不得放入发布附件。
