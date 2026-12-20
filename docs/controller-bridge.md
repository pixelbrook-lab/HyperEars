# 第三方控制器桥接

控制器可以向 HyperEars 上报电量和模式，并接收来自弹窗或设备卡片的控制请求。
该功能默认关闭。只有在使用可信的控制器时才打开「设置 → 第三方控制器桥接」。
打开后，具有蓝牙连接权限且共享身份的应用可以为已配对的受支持耳机提交状态。模块没有逐个应用的授权列表。

## 发送状态

控制器必须已获 `android.permission.BLUETOOTH_CONNECT` 权限，并在发送时使用
[BroadcastOptions.setShareIdentityEnabled](https://developer.android.com/reference/android/app/BroadcastOptions#setShareIdentityEnabled(boolean))。
模块使用系统提供的包名和 UID，忽略自行声明的回调包名。未共享身份的广播会被忽略。

以下示例中 `address` 取自用户已配对的目标耳机，`context` 为控制器应用的上下文。

```kotlin
val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
val update = Intent("dev.hyperears.action.EXTERNAL_CONTROLLER_UPDATE")
    .setPackage("com.android.bluetooth")
    .putExtra("address", address)
    .putExtra("left_battery", 86)
    .putExtra("right_battery", 84)
    .putExtra("case_battery", 61)
    .putExtra("noise_mode", "ANC")
    .putExtra("supported_noise_modes", "ANC,OFF,TRANSPARENCY")
    .putExtra("present", "POPUP")
context.sendBroadcast(update, null, options)
```

如果 ROM 限制向蓝牙进程发送广播，可将目标改为 `dev.hyperears`，由模块应用转发。权限与身份要求相同。
系统原生接管的设备和暂停状态下的模块不会接受更新。ROM 后台启动限制仍可能影响显示。

| 字段 | 取值 |
| --- | --- |
| `address` | 必填，已配对耳机的经典蓝牙地址。每副耳机独立保存状态 |
| `device_name`、`controller_name` | 可选，设备和控制器的显示名 |
| `form_factor` | `TWS` 或 `HEADPHONES` |
| `left_battery`、`right_battery`、`case_battery`、`overall_battery` | 0 至 100 的整数，组件电量优先于整机电量。省略字段可保留上次上报 |
| `left_charging`、`right_charging`、`case_charging`、`overall_charging` | 对应部件是否充电，布尔值 |
| `noise_mode` | `ANC`、`OFF`、`TRANSPARENCY` 或 `WIND` |
| `supported_noise_modes` | 用逗号分隔实际支持的模式，`NONE` 表示不提供控制 |
| `present` | `NONE` 仅更新状态，`AUTO` 采用用户的显示策略，`POPUP` 请求弹窗，`ISLAND` 请求超级岛 |

用户关闭连接展示时不拉起窗口。超级岛需要已连接设备和有效电量。
首次上报后，同一设备只接受原应用的增量更新或清除请求。未建立会话的临时数据最多保留 25 秒。

## 接收控制与结束

控制器接收定向广播 `dev.hyperears.action.EXTERNAL_CONTROLLER_COMMAND`。应校验发送方为系统蓝牙进程，
按 `address` 定位设备，并读取 `command`。`SET_NOISE_MODE` 携带 `noise_mode`，`REFRESH` 请求重新上报，
`CUSTOM_CONTROL` 携带当前版本的 `control_payload`。控制器完成硬件操作后应回读并重新上报真实状态。

结束控制时请从同一应用发送带地址的清除请求。缺少地址或地址无效的请求会被忽略。

```kotlin
val clear = Intent("dev.hyperears.action.EXTERNAL_CONTROLLER_CLEAR")
    .setPackage("com.android.bluetooth")
    .putExtra("address", address)
context.sendBroadcast(clear, null, options)
```

关闭桥接可清除外部状态，恢复内置协议的读数。调试日志或 Issue 中请隐藏设备地址。
