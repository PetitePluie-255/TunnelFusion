# TunnelFusion 改进方案与重构指南

本文档针对当前代码库与锁定的上游依赖（`chen08209/Clash.Meta` 及 `metacubex/tailscale`）进行逐行核查，梳理出需要修复的潜在缺陷与架构演进方案，按 **P0（缺陷与稳定性）→ P1（网络漫游与无损热更）→ P2（兼容性与可观测性）** 分阶段落地。


## 当前实现

- P0 已按 Service 会话管理隧道所有权。Headscale 控制域名的系统 DNS 策略独立于 MagicDNS 后缀。Android 撤销权限通过 `TunnelState.Revoked` 上报。
- 热更新复用同一 TUN。融合模式会保留已运行的 Tailnet adapter 和 DNS 注册。带代理节点订阅提供者、额外组网节点或按名称动态纳入全部节点的配置会重建 TUN。热更新失败时旧配置继续运行，已有连接能否持续取决于旧出站的关闭行为。
- 底层网络回调同步 DNS、网卡和网关。系统 DNS 使用并发安全的独立转发器。Tailscale 继续监听上游自身的网络事件，锁定的出站实现没有暴露注入事件的接口。
- IPv4-only 代理配置保留 Android 的 `::/0` 并拒绝公网 IPv6，防止旁路。融合模式仍允许组网 IPv6 及其 AAAA 查询。公网 AAAA 记录和公网 IPv6 流量由不同层处理。

---

## 一、改动总览与优先级矩阵

| 优先级 | 改动项 | 涉及文件 | 解决的核心问题 |
| :--- | :--- | :--- | :--- |
| **P0** | 移除实例级 `ownsTunnel` 状态位 | [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L19) | Service 实例销毁重建时，新实例 `ownsTunnel=false` 跳过关闭旧隧道，触发 Go 侧 `"a tunnel is already running"` 失败 |
| **P0** | 无条件固定协调器域名走 `system://` | [plan.go](../core/mobile/plan.go#L163-L168) | `dnsSuffix` 为空（默认值）时未设置 `ProxyServerNameserverPolicy`，融合模式下协调服务器域名可能走代理 DNS 造成死锁 |
| **P0** | 修复 `SearchDomains` 拆分与前台通知兜底校验 | [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L28-L58) | 多搜索域按逗号拼接后未拆分即传入 `addSearchDomain`；空请求兜底分支 `notificationId=0` 存在崩溃隐患 |
| **P1** | 物理网络漫游动态感知（DNS + 底层网络 + Tailscale Netmon） | [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L89-L99)、[runtime_android.go](../core/mobile/runtime_android.go#L82-L89) | Wi-Fi 切蜂窝或弱网恢复后，`system://` 仍指向失效的旧路由器 DNS，且 Tailscale `netmon` 缺失默认网卡与网关信息 |
| **P1** | 同路由拓扑下的免重建配置热更新 | [plan.go](../core/mobile/plan.go#L46-L50)、[runtime_android.go](../core/mobile/runtime_android.go#L61-L114)、[FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L42-L81) | 切换代理订阅或刷新规则时无条件断开并重建 Android TUN 接口，导致全机存量连接中断 |
| **P2** | 尊重订阅 IPv6 配置，按需收敛 `::/0` 路由 | [plan.go](../core/mobile/plan.go#L79-L104) | 强制开启 `raw.IPv6=true` 且下发 `::/0`，在纯 IPv4 物理网络或不支持 IPv6 的代理节点下导致应用请求超时 |
| **P2** | 区分“主动关闭”与“系统撤销权限 (`Revoked`)” | [FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt#L50-L56)、[FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L116-L124) | VPN 权限被系统或其他 VPN 抢占时仅上报 `Stopped`，宿主无法区分正常关闭与异常被踢 |

---

## 二、改造后的运行期架构流转

```mermaid
sequenceDiagram
    participant Host as "宿主 App (Main Thread)"
    participant Facade as "FusionVpn"
    participant Svc as "FusionVpnService (Worker)"
    participant CM as "ConnectivityManager"
    participant Go as "Go Core (mihomo + tailscale)"

    Host->>Facade: "start(context, config, id, notification)"
    Facade->>Svc: "startForegroundService + desired = Request"
    Svc->>Go: "Mobile.buildPlan(json)"
    alt "TUN 拓扑未变且隧道已运行"
        Svc->>Go: "plan.reconfigure() 热更新规则与节点"
    else "首次启动或 TUN 路由集合变化"
        Svc->>Go: "Mobile.stop() 幂等清理旧状态"
        Svc->>Svc: "Builder.establish() 建立新 TUN fd"
        Svc->>Go: "plan.start(fd, protector, home, dns)"
        Svc->>CM: "registerNetworkCallback (NOT_VPN + INTERNET)"
    end
    Svc-->>Facade: "TunnelState.Running(mode)"

    CM-->>Svc: "onLinkPropertiesChanged (Wi-Fi -> 5G)"
    Svc->>Svc: "setUnderlyingNetworks([network])"
    Svc->>Go: "Mobile.updateNetwork(ifName, gateway, dnsCsv)"
    Note over Go: "1. dns.UpdateSystemDNS + FlushCache<br/>2. iface.FlushCache()<br/>3. netmon.UpdateLastKnownDefaultRoute*"
```

---

## 三、分阶段详细修改方案

### 阶段一（P0）：关键缺陷与竞态修复

#### 1. 消除 `ownsTunnel` 跨实例失步（[FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt)）

> [!IMPORTANT]
> `FusionVpnService.worker` 与 Go 侧 `activeConfig` 均为进程级全局单例，而 `FusionVpnService` 可被 Android 系统销毁并创建新实例。将隧道持有标记保存在 Service 实例字段会导致新实例漏调 `Mobile.stop()`。

**修改方式**：
1. 删除 [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L19) 中的 `private var ownsTunnel = false`。
2. `closeTunnel()` 直接委托给 Go 侧已加锁且幂等的 `Mobile.stop()`：

```kotlin
private fun closeTunnel() {
    Mobile.stop()
}
```

3. 修复 [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L27-L33) 空请求兜底分支的 `notificationId` 合法性校验，以及 [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt#L56-L58) 的 `searchDomains` 逗号拆分：

```kotlin
// onStartCommand 空请求兜底分支：防止 id <= 0 触发 IllegalArgumentException
if (request == null) {
    val id = intent?.getIntExtra(NOTIFICATION_ID, 0) ?: 0
    val notification = intent?.getParcelableExtra<Notification>(NOTIFICATION)
    if (id > 0 && notification != null) {
        startForeground(id, notification)
    }
    stopWhenIdle()
    return START_NOT_STICKY
}

// apply() 中按逗号拆分搜索域并过滤空项
plan.searchDomains()
    .split(',')
    .filter { it.isNotEmpty() }
    .forEach { builder.addSearchDomain(it) }
```

---

#### 2. 无条件固定协调服务器域名走 `system://`（[plan.go](../core/mobile/plan.go)）

当前 [plan.go](../core/mobile/plan.go#L163-L168) 仅当 `domain != ""` 时才调用 `addTailnetDNS`，导致默认未传 `dnsSuffix` 时 Headscale 的 `control.Hostname()` 没有写入 `ProxyServerNameserverPolicy`。

**修改方式**：在 [plan.go](../core/mobile/plan.go#L163-L226) 中将协调器 DNS 绑定拆出并在 `addTailnet` 中无条件调用：

```go
	// 无论是否配置 MagicDNS 后缀，协调服务器域名都必须通过底层系统 DNS 解析
	pinControlHostDNS(&raw.DNS, control.Hostname())

	if domain != "" {
		rules = append(rules, "DOMAIN-SUFFIX,"+domain+","+tailnetProxy)
		plan.domains = []string{domain}
		raw.Sniffer.SkipDomain = append(raw.Sniffer.SkipDomain, "+."+domain)
		addTailnetDomainDNS(&raw.DNS, domain)
	}
```

```go
func pinControlHostDNS(dns *config.RawDNS, controlHost string) {
	if _, err := netip.ParseAddr(controlHost); err == nil {
		return
	}
	if len(dns.ProxyServerNameserver) == 0 {
		dns.ProxyServerNameserver = []string{"system://"}
	}
	if dns.ProxyServerNameserverPolicy == nil {
		dns.ProxyServerNameserverPolicy = orderedmap.New[string, any]()
	}
	dns.ProxyServerNameserverPolicy.Set(strings.ToLower(controlHost), "system://")
}

func addTailnetDomainDNS(dns *config.RawDNS, domain string) {
	if dns.NameServerPolicy == nil {
		dns.NameServerPolicy = orderedmap.New[string, any]()
	}
	dns.NameServerPolicy.Set("+."+domain, "ts://"+tailnetProxy)
	if dns.EnhancedMode != C.DNSFakeIP {
		return
	}
	switch dns.FakeIPFilterMode {
	case C.FilterBlackList:
		dns.FakeIPFilter = append(dns.FakeIPFilter, "+."+domain)
	case C.FilterRule:
		dns.FakeIPFilter = append([]string{"DOMAIN-SUFFIX," + domain + ",real-ip"}, dns.FakeIPFilter...)
	case C.FilterWhiteList:
		dns.EnhancedMode = C.DNSMapping
	}
}
```

---

### 阶段二（P1）：物理网络漫游感知与免断流热更新

#### 1. 底层物理网络动态联动（Wi-Fi ↔ 蜂窝切换）

> [!TIP]
> 锁定的上游 `metacubex/tailscale/net/netmon` 在 Android 平台提供了 `UpdateLastKnownDefaultRouteInterface` 与 `UpdateLastKnownDefaultGateway`，专门接收来自 Android `ConnectivityManager` 的默认路由网卡与网关变更；同时 `mihomo/dns` 在 Android 下提供了 `FlushCacheWithDefaultResolver()`。把这两者与 `NetworkCallback` 打通，可彻底解决切网后 DNS 假死与 Tailscale 漫游迟钝问题。

**第一步：在 [runtime_android.go](../core/mobile/runtime_android.go) 新增 `UpdateNetwork`**

```go
import (
	"github.com/metacubex/mihomo/component/iface"
	"github.com/metacubex/tailscale/net/netmon"
)

func parseSystemDNS(systemDNS string) []string {
	var servers []string
	for _, server := range strings.Split(systemDNS, ",") {
		if address, err := netip.ParseAddr(strings.TrimSpace(server)); err == nil {
			servers = append(servers, net.JoinHostPort(address.String(), "53"))
		}
	}
	return servers
}

// UpdateNetwork 同步 Android 活跃底层物理网络的网卡名、默认网关与系统 DNS。
func UpdateNetwork(ifName, gateway, systemDNS string) {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	dns.UpdateSystemDNS(parseSystemDNS(systemDNS))
	dns.FlushCacheWithDefaultResolver()
	iface.FlushCache()
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
	netmon.UpdateLastKnownDefaultGateway(gateway)
}
```

*(同时在 `Start` 中复用 `UpdateNetwork(ifName, gateway, systemDNS)` 或 `parseSystemDNS`)*

**第二步：在 [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt) 注册 `NetworkCallback` 并调用 `setUnderlyingNetworks`**

```kotlin
private data class UnderlyingSnapshot(
    val network: android.net.Network?,
    val interfaceName: String,
    val gateway: String,
    val dnsCsv: String,
)

private var networkCallback: ConnectivityManager.NetworkCallback? = null

private fun registerNetworkObserver() {
    if (networkCallback != null) return
    val cm = getSystemService(ConnectivityManager::class.java)
    val req = android.net.NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = syncUnderlyingNetwork()
        override fun onLinkPropertiesChanged(
            network: android.net.Network,
            linkProperties: android.net.LinkProperties,
        ) = syncUnderlyingNetwork()
        override fun onLost(network: android.net.Network) = syncUnderlyingNetwork()
    }
    cm.registerNetworkCallback(req, callback)
    networkCallback = callback
}

private fun unregisterNetworkObserver() {
    val callback = networkCallback ?: return
    networkCallback = null
    runCatching {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
    }
}

private fun syncUnderlyingNetwork() {
    val snap = captureUnderlying()
    runCatching {
        setUnderlyingNetworks(snap.network?.let { arrayOf(it) } ?: emptyArray())
    }
    worker.execute {
        Mobile.updateNetwork(snap.interfaceName, snap.gateway, snap.dnsCsv)
    }
}

private fun captureUnderlying(): UnderlyingSnapshot {
    val cm = getSystemService(ConnectivityManager::class.java)
    val candidates = (listOfNotNull(cm.activeNetwork) + cm.allNetworks).distinct()
    val underlying = candidates.firstOrNull { net ->
        val caps = cm.getNetworkCapabilities(net)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    val links = underlying?.let(cm::getLinkProperties)
    val ifName = links?.interfaceName.orEmpty()
    val gateway = links?.routes
        ?.firstOrNull { it.isDefaultRoute && it.hasGateway() }
        ?.gateway?.hostAddress.orEmpty()
    val dns = links?.dnsServers
        ?.mapNotNull { it.hostAddress }
        ?.joinToString(",")
        .orEmpty()
    return UnderlyingSnapshot(underlying, ifName, gateway, dns)
}
```

> [!NOTE]
> 在隧道启动成功后注册 `registerNetworkObserver()`，在关闭隧道（`stopWhenIdle` / `onDestroy`）时调用 `unregisterNetworkObserver()`，避免泄漏回调。

---

#### 2. 免重建 TUN 的配置热更新（`Reconfigure`）

当宿主在“仅代理”下切换不同订阅文件，或在“融合模式”下更新分流规则时，Android `VpnService` 所需的地址、MTU、路由表和搜索域往往**完全没有变化**。此时可以复用已建立的 `sing_tun.Listener`，只热替换 mihomo 内部配置：

1. **在 [plan.go](../core/mobile/plan.go) 为 `Plan` 增加拓扑指纹方法**：
   ```go
   func (plan *Plan) InterfaceSignature() string {
   	return fmt.Sprintf("%s|%s|%d|%s|%s",
   		plan.Address4(), plan.Address6(), plan.MTU(),
   		plan.Routes(), plan.SearchDomains())
   }
   ```
2. **在 [runtime_android.go](../core/mobile/runtime_android.go) 增加 `Reconfigure` 方法**：
   - 校验当前 `listener != nil && activeConfig != nil`；
   - 解析新配置 `cfg, err := config.ParseRawConfig(plan.raw)`；
   - 保存旧 `oldCfg := activeConfig`，执行 `activeConfig = cfg` 与 `executor.ApplyConfig(cfg, true)`；
   - 遍历关闭 `oldCfg` 中旧的 `Proxies`、`Providers`、`RuleProviders`，而**不关闭 `listener`（TUN fd）**。
3. **在 [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt) 中按签名分支**：
   - 记录当前生效的 `activeSignature: String?`；
   - 在 `apply()` 中若 `activeSignature == plan.interfaceSignature()`，直接调用 `plan.reconfigure()` 并上报 `Running`，省去 `closeTunnel()` + `builder.establish()`。

---

### 阶段三（P2）：IPv6 策略兼容与宿主状态可观测性

#### 1. 尊重用户订阅的 IPv6 配置（[plan.go](../core/mobile/plan.go)）

> [!WARNING]
> 当前 `hardenProfile` 硬编码将 `raw.IPv6` 和 `raw.DNS.IPv6` 设为 `true`，且代理模式无条件接管 `::/0`。在没有公网 IPv6 的移动网络或仅支持 IPv4 的代理节点上，这会导致浏览器与 App 优先尝试 IPv6 并超时卡顿。

**建议调整规则**：
- **仅代理 (`PROXY`)**：
  - `hardenProfile` **不再强制覆盖**用户 YAML 中的 `raw.IPv6` 与 `raw.DNS.IPv6`。
  - `plan.routes` 始终包含 `0.0.0.0/0`；仅当 `raw.IPv6 == true` 时才向 `plan.routes` 添加 `::/0`。
- **仅组网 (`TAILNET`)**：
  - 默认启用 `raw.IPv6 = true`（保障 Tailscale `fd7a:115c:a1e0::/48` 内网 IPv6 互通），路由保持按需接管不变。
- **融合模式 (`PROXY_AND_TAILNET`)**：
  - 若用户的 `proxyYaml` 显式设置 `ipv6: false`：内核保持 `raw.IPv6 = true` 以支撑 Tailnet 内部 IPv6，但 **Android TUN 路由不下发 `::/0`**，仅下发 `0.0.0.0/0` + Tailnet IPv6 网段（`fd7a:115c:a1e0::/48`、IPv6 `subnetRoutes`、`dnsIPv6/128`），且公网 DNS 关闭 `AAAA`（`raw.DNS.IPv6 = false`），实现“组网可用 IPv6、公网不误走 IPv6”。

---

#### 2. 区分系统撤销 VPN 权限（[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt) & [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt)）

在 `TunnelState` 中补充 `Revoked` 状态，方便宿主 UI 给出明确提示并同步开关状态：

```kotlin
sealed interface TunnelState {
    data object Stopped : TunnelState
    data object Revoked : TunnelState
    data class Starting(val mode: TunnelMode) : TunnelState
    data class Running(val mode: TunnelMode) : TunnelState
    data object Stopping : TunnelState
    data class Failed(val mode: TunnelMode, val message: String) : TunnelState
}
```

- 在 `FusionVpn.reportStopped()` 中保持现有保护：`if (desired == null && mutableState.value !is TunnelState.Failed && mutableState.value !is TunnelState.Revoked)` 时才置为 `Stopped`。
- 在 `FusionVpnService.onRevoke()` 中通过 `FusionVpn.reportRevoked(revoked)` 将状态切换为 `TunnelState.Revoked`，随后清理隧道并 `stopSelf`。

---

#### 3. 可选增强：Tailnet 异步预热与日志桥接

目前内嵌 Tailscale 节点在首次匹配连接或 DNS 查询时才惰性调用 `ensureStarted` 登录协调器（首次访问会有握手延迟，且预授权密钥错误不会反映在 `TunnelState` 上）。可按需补充：
- **后台预热**：在 `Start` / `Reconfigure` 完成后，若 `activeConfig.Proxies[tailnetProxy]` 存在，启动后台 goroutine 发起一次带超时的预热（例如通过向自身 Tailscale DNS transport 发起一条空探测或暴露预启动接口），提前完成 Headscale 控制面注册。
- **内核日志回调**：通过 `github.com/metacubex/mihomo/log.Subscribe()` 订阅 `WARNING` / `ERROR` 级别日志并回调给 Android `Logcat` 或宿主注册的 `TunnelLogger` 接口，便于真机排查证书、预授权密钥过期或 DERP 中继异常。

---

## 四、测试与验证清单

完成上述修改后，建议补充与执行以下验证：

1. **Go 单元测试（扩展 [plan_test.go](../core/mobile/plan_test.go)）**
   - 新增 `TestControlHostPinnedWithoutDNSSuffix`：验证 `Domain == ""` 时，`ProxyServerNameserverPolicy` 依然将 `headscale.example.org` 绑定到 `system://`。
   - 新增 `TestIPv4OnlyProfileDoesNotHijackGlobalIPv6`：验证 `proxyYaml` 设置 `ipv6: false` 时，仅代理与融合模式的 `plan.Routes()` 均不包含 `::/0`，且融合模式仍包含 `fd7a:115c:a1e0::/48`。
   - 运行命令：`(cd core && go test -v -tags=with_gvisor ./...)`
2. **Android 构建与静态检查**
   - `GOOS=android GOARCH=arm64 CGO_ENABLED=0 sh -c 'cd core && go vet -tags=with_gvisor ./mobile'`
   - `./gradlew :android:assembleDebug -PtunnelTargets=android/arm64`
3. **真机场景回归**
   - **切网漫游测试**：连接家庭 Wi-Fi 启动“同时启用”模式 → 关闭手机 Wi-Fi 切换至 5G → 验证公网网页、`MagicDNS` 域名、子网路由设备均无需重启 VPN 即可继续访问。
   - **热切换测试**：保持下载或长连接不断，调用 `FusionVpn.start` 传入修改了分流规则的新 `proxyYaml` → 验证 TUN 不闪断、新规则立即生效。
   - **抢占撤销测试**：运行中开启系统内另一个 VPN 应用 → 验证宿主 `FusionVpn.state` 收到 `TunnelState.Revoked`。
