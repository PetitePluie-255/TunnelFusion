# TunnelFusion

供宿主应用集成的 Android VPN 库，最低支持 Android 7.0（API 24）。复用 FlClash 锁定的 mihomo 分支及其 Tailscale 用户态出站。应用通过 Android 的一个 `VpnService` 管理代理和 Tailnet，库内没有 Activity 或界面。

| 模式 | 启动参数 | 路由 |
| --- | --- | --- |
| 仅代理 | `proxyYaml` | Android 流量按 mihomo 配置分流 |
| 仅组网 | `tailnet` | Android 仅接管 Tailnet 网段、指定的子网和 DNS；其余数据流量走系统网络 |
| 同时启用 | `proxyYaml` 和 `tailnet` | Tailnet 优先匹配，其他流量按 mihomo 配置分流 |
| 关闭 | `FusionVpn.stop()` | 释放 Android VPN |

## 构建

需要 JDK 17、Go 1.27、Android SDK 37 和 NDK 29.0.14206865。将 Go 加入 `PATH`，设置 `ANDROID_HOME`，或者在 Git 忽略的 `local.properties` 里设置 `sdk.dir`。

```sh
./gradlew :android:assembleRelease
```

产物在 `android/build/outputs/aar/`。默认构建 ARM64、ARM 和 x86-64，也可以用 `-PtunnelTargets=android/arm64` 只构建 ARM64。通过 Gradle 项目依赖接入时，Kotlin Coroutines 会自动传递。直接使用 AAR 的宿主请同时依赖 `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0`。

## Compose 宿主应用

`:app` 是 Phase 2 的可安装应用。`:android` 仍可由其他宿主单独集成。

```sh
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

APK 位于 `app/build/outputs/apk/debug/` 与 `app/build/outputs/apk/release/`（未通过 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 指定正式签名库时，Release 构建默认回退使用本机 Debug 签名以便直接安装验证）。先在「代理」导入 Mihomo YAML，或在「组网」填写协调服务器、设备名和可选的密钥、MagicDNS 后缀与子网。回到首页，打开需要的通路并完成系统 VPN 授权。首页的「组网路由已就绪」表示 Android 已安装路由。组网节点在 VPN 启动后于后台开始连接协调器。

代理页支持切换转发模式、选择与测试策略组、刷新远程订阅和查看活跃连接。「关闭全部连接」只关闭连接。组网页从内嵌节点读取真实协调器状态、分配地址和可见对端。设置页支持按应用分流和调整 MTU，诊断页查看近期内核日志。

组网页可以检查并清除已保存的本地节点状态。清除前需确认，运行中正在使用的身份由 SDK 保留。代理配置与组网表单存于应用私有目录，预授权密钥仅存于进程内存。

## 宿主接入

在主线程调用 `FusionVpn.prepare(context)`。如果它返回 Intent，由宿主启动系统授权页面，授权成功后再调用 `start`。使用正整数通知 ID，并传入宿主创建的前台服务通知。Android 8 及以上需要事先创建对应的通知渠道。

以 Android 17 或更高版本为目标的宿主，如果需要直连局域网设备或同一局域网里的协调服务器，请在宿主清单中声明并按需申请 `ACCESS_LOCAL_NETWORK`。[Android 局域网权限文档](https://developer.android.com/privacy-and-security/local-network-permission)

```kotlin
val tailnet = TailnetConfig(
    controlUrl = "https://headscale.example.org",
    hostname = "android-phone",
    authKey = enrollmentKey,
    dnsSuffix = "home.example.org",
    subnetRoutes = listOf("192.168.80.0/24"),
)

if (proxyEnabled || tailnetEnabled) {
    val config = TunnelConfig(
        proxyYaml = if (proxyEnabled) profileYaml else null,
        tailnet = if (tailnetEnabled) tailnet else null,
    )
    FusionVpn.start(context, config, notificationId, notification)
} else {
    FusionVpn.stop()
}
```

两个开关都关时调用 `FusionVpn.stop()`。切换模式或更新订阅时传入新的配置。路由、搜索域、MTU 与应用分流设置相同且代理配置支持热更新时，库会复用 Android VPN 接口（即使变更组网身份参数也可热替换内嵌组网实例）。配置含代理节点订阅提供者或其他有状态组网节点时，更新会重建接口，已有连接可能中断。

宿主可以收集 `FusionVpn.state`。其中 `Running` 表示 Android VPN 已准备好，内嵌组网节点的认证状态通过 `tailnetStatus()` 单独查询。`UpdateFailed` 表示热更新失败，旧配置仍运行。`Revoked` 表示 Android 撤销了 VPN 权限。

首次加入 Headscale 时传入预授权密钥。密钥通过内存传递，节点状态保存在宿主应用的私有目录，之后可使用同一协调服务器 URL 和设备名省略密钥。子网需先在 Headscale 批准，再将对应网段列入 `subnetRoutes`。可用 `dnsSuffix` 指定 Headscale 的 MagicDNS 域名。Headscale 协调服务器域名固定由当前底层网络的 DNS 解析。底层网络切换时，库同步 DNS、网卡和网关。应用自带 DoH 或 Android 严格私人 DNS 的行为需要在目标设备上单独验证。

代理配置显式设为 `ipv6: false` 时，公网 IPv6 仍由 VPN 接管并拒绝，避免流量绕过代理。融合模式下，Tailnet 的 IPv6 网段和 MagicDNS AAAA 查询仍可用。

当前接入范围是手机主动访问组网设备和服务，子网路由由宿主显式指定。手机端服务入站、Exit Node、协调器管理和 Always-on VPN 不在这个库版本的功能范围内。

## 验证

```sh
(cd core && go test -tags=with_gvisor ./...)
GOOS=android GOARCH=arm64 CGO_ENABLED=0 sh -c 'cd core && go vet -tags=with_gvisor ./mobile'
./gradlew :android:assembleDebug -PtunnelTargets=android/arm64
```

在真机的宿主应用中，依次试仅代理、仅组网、同时启用和关闭。仅组网时分别访问已知 Tailnet IP、MagicDNS 名称、已批准的子网地址和公网网站。同时启用时再验证一条走代理的公网规则。最后验证关闭、快速切换，以及系统撤销 VPN 权限后宿主收到的状态。

## 上游

- [FlClash](https://github.com/chen08209/FlClash)
- [FlClash 使用的 mihomo 源码](https://github.com/chen08209/Clash.Meta/tree/fea29264f541cba170bb8b7dda84697aa1dbcc3b)
- [Tailscale](https://github.com/tailscale/tailscale) 和 [mihomo 使用的 Tailscale 分支](https://github.com/MetaCubeX/tailscale)

项目授权见 [LICENSE](LICENSE)。
