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
$apk = '.\HyperEars-v4.1.0-custom.6.apk'
apksigner verify --verbose --print-certs $apk
Get-FileHash -Algorithm SHA256 -LiteralPath $apk
Get-Content -LiteralPath "$apk.sha256"
```

`Signer #1 certificate SHA-256 digest` 应与本页指纹一致。文件摘要随版本变化，应与下载的 `.sha256` 一致。
两个摘要对应的对象不同。文件、证书或包名有一项不符时停止安装。

## Windows 安装脚本

在源码根目录运行 [install-release.ps1](../tools/install-release.ps1)。需要 JDK 17、Android SDK Build Tools 和新版本的 Platform Tools。
设置 `ANDROID_HOME` 或通过 `-BuildTools` 指定含有 `apksigner.bat` 和 `aapt2.exe` 的目录。
命令中的 APK 路径按实际位置调整。

```powershell
$apk = '.\HyperEars-v4.1.0-custom.6.apk'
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
