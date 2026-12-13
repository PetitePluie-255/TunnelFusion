# TunnelFusion Phase 2 技术方案与根因解决指南

> **关联文档**：[核心改造指南](./MODIFICATION_GUIDE.md) · [UI/UX 设计规范](./UI_DESIGN.md) · [HTML 交互设计稿](./ui_prototype.html)
>
> **设计稿已同步 Phase 2**：转发模式四档（跟随订阅 / 规则 / 全局 / 直连，全局模式仅展示剥离组网节点后的「全局出口」组）、组网协调器真实状态徽章（在线 / 需重新认证 / 未连接）与本机分配 IP、订阅「更新 / 删除」（运行中订阅受保护）、单条连接断开、分应用三档模式（全部 / 绕过所选 / 仅代理所选，含搜索与自动排除本应用）、可切换 MTU、外观三档、来源过滤的环形日志抽屉，以及底层参数面板中新增的 `routingMode` / `selectedProxies` / `appRouting` / `mtu` 字段。

本文档为 Phase 2 的完整工程落地方案。所有设计遵循两个硬性原则：
1. **零上游侵入**：不修改、不 Fork `chen08209/Clash.Meta` 或 `metacubex/tailscale` 源码，保证未来随时可通过 `go.mod` 无冲突同步上游提交。
2. **从根因解决而非表层规避**：在内核数据模型与生命周期边界上彻底消除状态黑盒、规则击穿、配置串台、TUN 签名漏判与密钥丢失问题。

---

## 一、全局改动概览与模块职责

| 编号 | 解决的核心问题 | 涉及模块与文件 | 根因解决策略摘要 |
| :--- | :--- | :--- | :--- |
| **1** | 内嵌 Tailscale 状态黑盒、惰性登录与切网唤醒慢 | `core/mobile/tailnet_outbound.go`（新增）、[plan.go](../core/mobile/plan.go)、[runtime_android.go](../core/mobile/runtime_android.go)、[network_android.go](../core/mobile/network_android.go) | 基于上游公开的 `tsnet.Server` + `outbound.NewBase` + `adapter.NewProxy` 在本仓直接实现 `managedTailnet`：直接持有 `LocalClient()`、启动后异步预热登录，并在物理切网时调用 `Sys().NetMon.InjectEvent()` 毫秒级唤醒 Magicsock |
| **2** | 切换 `Rule/Global/Direct` 击穿组网优先级 & `GLOBAL` 混入组网节点 | [plan.go](../core/mobile/plan.go)、[runtime_android.go](../core/mobile/runtime_android.go)、[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt) | `parsePlan` 从内核 `GLOBAL` 策略组及 `ReservedName` 提供者候选池中彻底剔除 `TunnelFusion-Tailnet`；`TunnelConfig` 增加 `routingMode` 字段走 `Reconfigure` 重建规则链，不调跳过规则引擎的 `tunnel.SetMode` |
| **3** | 热更/重启丢失手选节点 & 多订阅共用 `cache.db` 串台 | [plan.go](../core/mobile/plan.go)、`core/mobile/proxies.go`（新增）、[HostStore.kt](../app/src/main/java/dev/tunnelfusion/app/HostStore.kt) | `hardenProfile` 强制关闭全局 `StoreSelected`；`Reconfigure` 在内核层自动继承同名策略组选点，同时 `:app` 按 `Profile.id` 独立持久化并在启动时重放 `selectedProxies` |
| **4** | 分应用 VPN 修改不生效（漏重建 TUN）与自身回环风险 | [FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)、[FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt)、[AndroidManifest.xml](../app/src/main/AndroidManifest.xml) | 引入 `AppRouting` 模型并纳入 `FusionVpnService` 的 Android 侧会话签名（签名变化强制重建 `Builder`），白名单自动剔除宿主自身包名防死循环，忽略已卸载包异常 |
| **5** | 实时网速、连接控制与内核日志跨 JNI 耗电及阻塞风险 | `core/mobile/observability.go`（新增）、[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt) | 流量与连接采用前台生命周期驱动的分级 Pull 拉取，提供独立 `closeAllConnections()`（不断开 VPN）；日志采用 Go 侧单消费者环形队列 + 序号增量读取 |
| **6** | Phase 1 遗留：二次保存冲掉内存预授权密钥 & 订阅源增删刷管理 | [HostModel.kt](../app/src/main/java/dev/tunnelfusion/app/HostModel.kt)、[HostStore.kt](../app/src/main/java/dev/tunnelfusion/app/HostStore.kt)、[ConfigurationPages.kt](../app/src/main/java/dev/tunnelfusion/app/ConfigurationPages.kt) | 同一 `(controlUrl, hostname)` 密码框留空时保留内存中 `enrollmentKey`（配合主动预热快速落盘 `tailscaled.state`）；补齐订阅删除（含运行态保护）、URL 刷新与流量配额头解析 |

---

## 二、核心方案详细设计

### 1. 零上游侵入的自托管组网出站（`managedTailnet`）

#### 1.1 架构原理
上游 `mihomo` 虽然未导出 `outbound.Tailscale.server`，但组装组网出站所需的全部接口均为公开 API：
- `github.com/metacubex/tailscale/tsnet.Server`
- `github.com/metacubex/mihomo/adapter.NewProxy` 与 `adapter/outbound.{NewBase, NewConn, NewPacketConn}`
- `github.com/metacubex/mihomo/dns.{RegisterTailscaleDnsClient, NewResolverFromClient}`
- `github.com/metacubex/mihomo/component/{ca, dialer, resolver}`（且上游 `outbound` 包的 `init()` 仍会自动完成 Android `anet` 网卡枚举钩子注册）

通过新增 `core/mobile/tailnet_outbound.go` 自建 `managedTailnet`：
1. **统一 `Start` 与 `Reconfigure` 的配置路径**：
   - 在 [plan.go](../core/mobile/plan.go) 的 `addTailnet` 中，不再向 `raw.Proxy` 写入 `"type": "tailscale"`，而是**始终写入轻量占位节点**：
     ```go
     raw.Proxy = append(raw.Proxy, map[string]any{
     	"name": tailnetProxy, "type": "direct", "udp": true,
     })
     ```
   - 组网真实参数保存在 `Plan.tailnet *tailnetSettings` 与 `Plan.tailnetIdentity [32]byte` 中。原先为规避重复注册而编写的 `Plan.reloadConfig()` 特殊克隆逻辑可以直接删除。
2. **实例注入、复用与主动异步预热**：
   - `Start` 时：若 `plan.tailnet != nil`，创建 `*managedTailnet`，用 `adapter.NewProxy(managed)` 替换 `cfg.Proxies[tailnetProxy]`，并在 `executor.ApplyConfig(cfg, true)` 后调用 `managed.StartAsync()` **后台主动连接协调器**（消除首次访问内网才握手的延迟，使预授权密钥在数秒内完成注册落盘，同时第一时间暴露密钥过期问题）。
   - `Reconfigure` 时：若新旧 `plan.tailnetIdentity` 相同，直接将正在运行的 `activeTailnet` 注入新 `cfg.Proxies[tailnetProxy]`；若组网参数变化或关闭，安全 `Close()` 旧实例并按需启动新实例。
3. **物理切网毫秒级唤醒 Magicsock**：
   - 在 [network_android.go](../core/mobile/network_android.go) 的 `updateNetwork` 末尾，不仅更新 `netmon.UpdateLastKnownDefaultRouteInterface` 与 `Gateway`，还直接向运行中的 `tsnet.Server` 注入链路变更事件：
     ```go
     if activeTailnet != nil {
     	activeTailnet.NotifyNetworkChange()
     }
     ```
   - `NotifyNetworkChange()` 内部通过 `tsnet.Server.Sys()` 拿到公开的 `*netmon.Monitor` 并调用 `InjectEvent()`：
     ```go
     func (t *managedTailnet) NotifyNetworkChange() {
     	if !t.started.Load() {
     		return
     	}
     	if sys := t.server.Sys(); sys != nil {
     		if nm, ok := sys.NetMon.GetOK(); ok && nm != nil {
     			nm.InjectEvent()
     		}
     	}
     }
     ```
   - 这顺手根治了 Phase 1 中“上游未暴露 `InjectEvent`、切网需等待轮询周期”的遗留限制。

#### 1.2 `managedTailnet` 关键实现骨架（`core/mobile/tailnet_outbound.go`）

```go
type managedTailnet struct {
	*outbound.Base
	options       tailnetSettings
	stateDir      string
	server        *tsnet.Server
	dialer        C.Dialer
	dnsResolver   *dns.Resolver
	unregisterDNS func()

	ctx       context.Context
	cancel    context.CancelFunc
	startOnce sync.Once
	readyCh   chan struct{}
	readyOnce sync.Once
	startErr  error
	started   atomic.Bool
}
```

- **构造与 DNS 桥接**：
  - `StateDir` 使用 `C.Path.Resolve(plan.stateDir)`；
  - `tsnet.Server` 配置 `SystemDialer` / `SystemPacketListener`（走 `outbound.NewBase` 创建的受 `protectSocket` 保护的物理网卡 dialer）、`ExtraRootCAs: ca.GetCertPool()`、`LookupHook`（走 `resolver.ProxyServerHostResolver`，配合已固定的 `controlHost -> system://` 策略）；
  - 注册 `dns.RegisterTailscaleDnsClient(tailnetProxy, tailnetDNSTransport{t})`（实现 `Address() string`、`ResetConnection()`、`ExchangeContext(ctx, *D.Msg) (*D.Msg, error)` 三个公开方法即自动满足 `dns.dnsClient` 接口）。
- **`AcceptRoutes` 偏好同步**：
  - `server.Start()` 成功后，通过 `lc, err := t.server.LocalClient()` 调用 `lc.EditPrefs(ctx, &ipn.MaskedPrefs{RouteAll: len(t.options.SubnetRoutes) != 0, RouteAllSet: true})`。
- **组网实时状态快照接口 `TailnetStatus() (string, error)`**：
  - 当组网未启用时返回 `{"enabled": false}`；
  - 当组网正在初始化且 `LocalClient()` 尚未就绪时返回 `{"enabled": true, "backendState": "Starting", ...}`；
  - 就绪后调用 `lc.Status(ctx)`（带 2 秒超时），提取并返回精简 JSON：
    - `backendState`: `"Starting"` | `"Running"` | `"NeedsLogin"` | `"Stopped"` | `"Failed"`（若 `startErr != nil` 附带 `error` 字段）
    - `self`: `{ "hostname", "dnsName", "ipv4", "ipv6", "online" }`
    - `peers`: 数组，每项包含 `{ "id", "hostname", "dnsName", "os", "ips", "online", "active", "directAddr" (CurAddr), "relay" (Relay), "rxBytes", "txBytes", "primaryRoutes" (过滤掉 /0 默认路由后的宣告子网列表) }`
- **对端连通性探测 `PingTailnetPeer(ip string) (string, error)`（可选）**：
  - 调用 `lc.Ping(ctx, netip.MustParseAddr(ip), tailcfg.PingDisco)`（超时 3 秒），返回 `{ "latencyMs", "directEndpoint", "derpRegion" }`。

---

### 2. 转发模式动态切换与 `GLOBAL` 候选池内核级隔离

#### 2.1 从内核 `GLOBAL` 策略组彻底剥离 `TunnelFusion-Tailnet`
`config.ParseRawConfig` 解析完成后，会自动将所有代理节点收集进 `cfg.Providers[provider.ReservedName]` 供内置 `GLOBAL` 策略组使用。为防止公网 `GLOBAL` 模式或包含全部节点的策略组把公网流量导入组网通道，在 [runtime_android.go](../core/mobile/runtime_android.go) 的 `attachManagedTailnet(cfg, ...)` 中执行**内核级剥离**：

1. `cfg.Proxies[tailnetProxy] = adapter.NewProxy(managed)`（供置顶的 `IP-CIDR` / `DOMAIN-SUFFIX` 规则直接命中）。
2. 从 `cfg.Providers[provider.ReservedName]` 乃至任何引用了 `tailnetProxy` 的策略组底层切片中**移除** `tailnetProxy` 占位项（而非像之前那样把它替换进去），并在 `GLOBAL` 当前默认选中了 `tailnetProxy` 时回退到 `DIRECT` 或首个真实代理节点。
3. 结果：`TunnelFusion-Tailnet` 在内核中仅作为专属路由目标存在，永远不会出现在任何面向用户的策略组列表或 `GLOBAL` 出口候选中。

#### 2.2 一等公民的 `routingMode` 覆盖机制
由于 `tunnel.SetMode(Global/Direct)` 会直接短路规则引擎导致组网规则和 `limitPublicIPv6` 失效，转发模式切换通过 `Plan` 合成层原生支持：

1. 在 `TunnelConfig`（Kotlin）与 `settings`（Go JSON）中新增可选字段：
   - Kotlin: `enum class ProxyRoutingMode { FOLLOW_PROFILE, RULE, GLOBAL, DIRECT }`（默认 `FOLLOW_PROFILE`）。
2. 在 [plan.go](../core/mobile/plan.go) 的 `BuildPlan` 中，读取 YAML 得到 `raw` 后、调用 `addTailnet` 与 `limitPublicIPv6` **之前**应用覆盖：
   ```go
   switch options.RoutingMode {
   case "rule":
   	raw.Mode = tunnel.Rule
   case "global":
   	raw.Mode = tunnel.Global
   case "direct":
   	raw.Mode = tunnel.Direct
   }
   ```
3. 随后原有的 `addTailnet`（`prependRules`）和 `limitPublicIPv6` 会自动把 `Global` / `Direct` 安全编译为：`[Tailnet 置顶规则] -> [公网 IPv6 防泄露规则（如适用）] -> [MATCH,GLOBAL 或 MATCH,DIRECT]`，并通过免断流 `Reconfigure()` 在毫秒级热更新生效，TUN 不闪断、组网不掉线、原始 YAML 字符串不被篡改。

---

### 3. 策略组查询、选点控制与多订阅独立状态继承

#### 3.1 根绝 `cache.db` 多订阅同名策略组串台
在 [plan.go](../core/mobile/plan.go) 的 `hardenProfile(raw)` 中新增：
```go
raw.Profile.StoreSelected = false
```
彻底禁止内核使用单一全局 `$HOME/cache.db` 跨订阅覆盖策略组选点。

#### 3.2 内核选点接口与热更自动继承（`core/mobile/proxies.go`）
1. **状态快照读取 `ProxyGroups() (string, error)`**：
   - 按原配置声明顺序（及 `GLOBAL` 组，当有效模式为 `global` 时高亮提示）返回所有策略组：
     - `name`、`type`（`Selector` / `URLTest` / `Fallback` / `LoadBalance`）、`selectable`（是否实现 `outboundgroup.SelectAble`）、`now`（当前生效节点名）；
     - `proxies`：组内候选节点数组 `{ "name", "type", "udp", "delayMs" (取 LastDelay) }`（自动排除 `TunnelFusion-Tailnet`）。
2. **即时切节点 `SelectProxy(group, member string) error`**：
   - 在锁保护下查找 `activeConfig.Proxies[group]`，校验其 `Adapter()` 实现 `outboundgroup.SelectAble` 且 `member != tailnetProxy`，调用 `selector.Set(member)`。
3. **策略组并发测速 `URLTestGroup(group, url string, timeoutMs int64) (string, error)`**：
   - 默认测速地址 `https://www.gstatic.com/generate_204`，超时默认 `5000ms`；
   - 对目标策略组内节点使用受控并发（如信号量 `8`）调用 `proxy.URLTest(ctx, url, expectedStatus)`，返回最新 `{ nodeName: delayMs }` JSON 映射。
4. **双层选点一致性保障**：
   - **宿主配置层**：`TunnelConfig` 新增 `selectedProxies: Map<String, String> = emptyMap()`；`:app` 的 `Profile` 模型持久化 `selectedProxies: Map<String, String>`（按订阅 ID 严格隔离）。
   - **内核应用层**：
     - `Reconfigure()` 时：先采集 `old.Proxies` 中所有 `SelectAble` 的当前选点作为基底，再叠加本次 `Plan` 传入的 `selectedProxies`，在 `executor.ApplyConfig(cfg, true)` 后对新 `cfg.Proxies` 逐一重放有效选点；
     - `Start()` 时：在 `executor.ApplyConfig(cfg, true)` 后重放 `Plan` 传入的 `selectedProxies`。

---

### 4. 分应用 VPN（Per-App Routing）与 Android TUN 会话签名闭环

分应用黑白名单由 Android 内核在 `VpnService.Builder.establish()` 时绑定到 UID 路由规则，Go 层热更新无法改变已建立 TUN 的应用归属。必须在 `:android` SDK 层补齐完整签名闭环：

1. **SDK 数据模型（[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)）**：
   ```kotlin
   sealed interface AppRouting {
       data object All : AppRouting
       data class BypassSelected(val packages: Set<String>) : AppRouting
       data class OnlySelected(val packages: Set<String>) : AppRouting
   }
   ```
   在 `TunnelConfig` 中增加 `val appRouting: AppRouting = AppRouting.All`（以及可选 `val mtu: Int = 1500`）。
2. **防自回环与卸载容错（[FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt)）**：
   - **`OnlySelected`（白名单）**：在遍历调用 `builder.addAllowedApplication(pkg)` 前，**自动过滤掉 `packageName`（宿主自身包名）**，防止宿主自身的远程订阅拉取等请求落入自身 TUN 形成死循环（注意若过滤后有效包列表为空，抛出明确配置错误提示用户至少勾选一个目标应用）。
   - **`BypassSelected`（黑名单）**：遍历调用 `builder.addDisallowedApplication(pkg)`（内核出站 Socket 同时继续受 `protect(fd)` 保护）。
   - 捕获单个包名的 `PackageManager.NameNotFoundException` 并忽略（用户卸载了名单中的某个 App 时不能导致整个 VPN 无法启动）。
3. **Android 侧 TUN 会话签名比对**：
   - 在 `FusionVpnService` 中记录 `activeBuilderKey: BuilderKey?`（包含规范化后的 `AppRouting` 包集合与 `mtu`）：
     ```kotlin
     val builderKey = request.config.builderKey(packageName)
     if (owner === this && activeBuilderKey == builderKey && plan.canReconfigure()) {
         plan.reconfigure()
         ...
     }
     ```
   - 只要分应用模式或包名集合发生变化，`activeBuilderKey == builderKey` 为 `false`，自动跳过 `reconfigure()` 并重建 `VpnService.Builder`，确保内核 UID 规则 100% 即时生效。
4. **应用枚举权限（[app/src/main/AndroidManifest.xml](../app/src/main/AndroidManifest.xml)）**：
   - 添加标准 `<queries>` 块查询所有带启动入口的应用，无需申请高危权限即可满足常规分应用选择：
     ```xml
     <queries>
         <intent>
             <action android:name="android.intent.action.MAIN" />
             <category android:name="android.intent.category.LAUNCHER" />
         </intent>
     </queries>
     ```

---

### 5. 分级拉取式流量观测、独立连接管理与无阻塞环形日志

为避免后台无意义跨 JNI 唤醒与回调死锁，可观测性模块（`core/mobile/observability.go`）统一采用**内核无锁/轻量采集 + 前台生命周期按需 Pull**：

1. **轻量实时速率摘要 `TrafficSummary() string`**：
   - 直接读取 `statistic.DefaultManager.Now()`（`upBps`, `downBps`）、`Total()`（`upTotal`, `downTotal`）以及活跃连接总数 `connectionCount`；
   - `:app` 仅在界面处于 `Lifecycle.State.STARTED` 且 `TunnelState` 为运行态时以 `1s` 周期在 IO 协程拉取。
2. **活跃连接快照与独立断开接口（不关停 VPN）**：
   - `ConnectionsSnapshot() string`：仅当用户切到「代理 → 连接明细」子页时拉取。遍历 `statistic.DefaultManager.Snapshot().Connections`，对每条 `TrackerInfo` 输出：
     - `id`、`network`（`tcp`/`udp`）、`target`（域名或 `DstIP:DstPort`）、`rule`、`chains`、`upload`、`download`、`startTime`；
     - **`channel` 语义归类字段**：由 Go 侧根据 `Chain` 根出口精确判定——若含 `TunnelFusion-Tailnet` 标记为 `"tailnet"`，若为 `DIRECT` 标记为 `"direct"`，其余标记为 `"proxy"`，供 UI 直接渲染青/蓝/灰语义色条。
   - `CloseConnection(id string) bool`：查找 `DefaultManager.Get(id)` 并调用 `Close()`。
   - `CloseAllConnections() int`：遍历 `DefaultManager.Range` 关闭当前所有连接流并返回关闭数量，**完全不影响 `VpnService` 与 `managedTailnet` 的运行状态**（与首页调用 `FusionVpn.stop()` 的「全部断开」严格区分）。
3. **单消费者环形日志缓冲（`LogBuffer`）**：
   - 在 `init()` 启动唯一后台 goroutine 消费 `mihomoLog.Subscribe()`（内嵌 `managedTailnet` 的 `UserLogf` 亦通过 `mihomoLog.Infoln("[Tailscale] ...")` 汇入同一管道）；
   - 写入容量为 `300` 条的互斥环形切片，每条记录分配单调递增 `seq int64`、时间戳、级别（`info`/`warning`/`error`）及来源标签（`tailscale` / `mihomo`）；
   - 导出 `ReadLogs(afterSeq int64) string` 与 `ClearLogs()`：UI 打开「诊断」抽屉时仅增量拉取 `seq > lastSeq` 的新日志，后台息屏期间零 JNI 调用开销。

---

### 6. 收敛 Phase 1 遗留的两项客户端体验问题

#### 6.1 同会话二次保存组网表单保留未消费密钥（[HostModel.kt](../app/src/main/java/dev/tunnelfusion/app/HostModel.kt)）
- **根因双重闭环**：
  1. 有了第 1 节 `managedTailnet.StartAsync()` 的启动后主动预热登录，只要组网开启过一次，协调器握手成功后就会立即落盘 `tailscaled.state`，不再迟迟等待首包流量。
  2. 在 `HostModel.saveEnrollment(entry, key, authorize)` 中修复内存密钥覆盖逻辑：
     ```kotlin
     val previous = settings.value.enrollment
     val sameIdentity = previous != null &&
         previous.controlUrl == entry.controlUrl &&
         previous.hostname == entry.hostname
     val auth = key.ifBlank { null } ?: enrollmentKey.takeIf { sameIdentity }
     ```
     - 若用户在同一 `(controlUrl, hostname)` 下仅修改了 `dnsSuffix` 或 `subnetRoutes` 且密码框留空，自动沿用当前进程内存中的 `enrollmentKey`；
     - 若用户输入了新密钥则覆盖；若用户切换了 `controlUrl` / `hostname` 或执行了 `resetTailnetState` 则自动清空旧 `enrollmentKey`。

#### 6.2 订阅源完整生命周期管理（[HostStore.kt](../app/src/main/java/dev/tunnelfusion/app/HostStore.kt) & [ConfigurationPages.kt](../app/src/main/java/dev/tunnelfusion/app/ConfigurationPages.kt)）
1. **扩展 `Profile` 持久化模型**（向后兼容已有 `host-settings.json` `opt*` 字段）：
   ```kotlin
   internal data class SubscriptionQuota(
       val uploadBytes: Long,
       val downloadBytes: Long,
       val totalBytes: Long,
       val expireEpochSeconds: Long?,
   )

   internal data class Profile(
       val id: String,
       val name: String,
       val yaml: String,
       val sourceUrl: String? = null,
       val updatedAtMillis: Long = System.currentTimeMillis(),
       val quota: SubscriptionQuota? = null,
       val selectedProxies: Map<String, String> = emptyMap(),
   )
   ```
2. **远程订阅刷新与配额头解析**：
   - 在 `downloadProfile(address)` 中顺带解析 HTTP 响应头 `Subscription-Userinfo`（格式 `upload=...; download=...; total=...; expire=...`）与 `Content-Disposition` 名称；
   - 对含有 `sourceUrl` 的订阅项提供 **「更新」** 动作：下载并通过 `FusionVpn.validateProxyProfile` 校验后替换 `yaml` 与 `updatedAtMillis`（保留原有的 `id`、`name` 与 `selectedProxies`）；若该订阅当前正处于激活运行态，自动触发一次 `request(...)` 热更新即时生效。
3. **订阅删除与运行态一致性保护**：
   - 非当前选中订阅：可直接删除并持久化。
   - 当前选中订阅（`profile.id == settings.selectedId`）：
     - 若当前公网代理通路**未启用**（`!state.value.activeMode().hasProxy()`）：允许删除，并将 `selectedId` 自动切至剩余列表第一项（列表为空则置 `null`）；
     - 若当前公网代理通路**正在运行**：若有其他可用订阅，提示先切换至其他订阅再删除；若已是唯一订阅，提示“当前订阅正在运行，请先关闭公网代理后再删除”（或在二次确认弹窗中提供“关闭公网代理并删除”一步完成操作，若组网原本开启则自动平滑降级为仅组网 `TAILNET` 模式）。

---

## 三、建议实施顺序与验证要求

建议按以下 3 个子批次推进 Phase 2，每步均可独立编译与回归测试：

1. **Step 1：核心层 `managedTailnet` + `GLOBAL` 隔离 + `routingMode` / `proxies` / `observability` Go 接口**
   - 新增 `core/mobile/tailnet_outbound.go`、`core/mobile/proxies.go`、`core/mobile/observability.go` 及对应 `_test.go`；
   - 单元测试验证：
     - `GLOBAL` 组候选节点中不包含 `TunnelFusion-Tailnet`；
     - `routingMode` 为 `global` / `direct` 时，组网 CIDR 与域名规则依旧置顶生效；
     - `Reconfigure` 前后同一 `tailnetIdentity` 的 `*managedTailnet` 指针保持不变，且 `SelectAble` 策略组的已选节点不会重置。
2. **Step 2：`:android` SDK 扩展（`AppRouting` 签名闭环 + 状态/统计/策略组/连接/日志 Kotlin 封装）**
   - 扩展 `TunnelConfig`、`FusionVpn` suspend / 只读查询接口与 `FusionVpnService` 的 `BuilderKey` 判定；
   - 验证修改 `AppRouting` 包列表时能正确跳过 `canReconfigure` 重建 TUN 接口，且 `OnlySelected` 自动剔除宿主自身包名。
3. **Step 3：`:app` Compose 界面补齐（对照 [ui_prototype.html](./ui_prototype.html)）**
   - 首页接入实时上下行网速与活跃连接跳转；
   - 代理页补齐三子页签（策略与节点 + 测速 + 转发模式切换 / 订阅源刷新、配额条与删除 / 连接明细语义色条与独立「关闭全部连接」）；
   - 组网页接入 `tailnetStatus()` 展示真实认证状态（含 `NeedsLogin` 琥珀色告警）、本机分配的 Tailnet IP、对端设备在线态、直连/DERP 路径、对端子网「接入此子网」快捷追加，以及修复 `HostModel` 同身份二次保存保留内存密钥；
   - 设置页补齐分应用选择抽屉，顶栏接入环形日志诊断抽屉。
