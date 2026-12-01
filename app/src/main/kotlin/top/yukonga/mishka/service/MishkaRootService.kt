package top.yukonga.mishka.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import top.yukonga.mishka.MishkaApplication
import top.yukonga.mishka.R
import top.yukonga.mishka.data.bridge.MishkaCoreBridge
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.data.repository.SubscriptionRepositoryImpl
import top.yukonga.mishka.data.store.ProfileTransformWriter
import top.yukonga.mishka.custom.runtime.TproxyAppFilter
import top.yukonga.mishka.platform.AppListProvider
import top.yukonga.mishka.platform.BootSession
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyServiceStatus
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StartupProgress
import top.yukonga.mishka.platform.StartupStep
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.TunMode
import top.yukonga.mishka.service.MishkaRootService.Companion.EXTRA_SUBMODE
import top.yukonga.mishka.service.TransitionWakeLock.releaseQuietly
import top.yukonga.mishka.util.describe
import top.yukonga.mishka.viewmodel.AppProxyMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock

/**
 * ROOT 模式前台服务（承载 ROOT TUN / ROOT TPROXY / ROOT EBPF 三个 submode）。
 * 不经过 VpnService，mihomo 以 root 权限运行：
 * - RootTun：mihomo 自行创建 TUN 设备 + sing-tun auto-route 管路由表；
 * - RootTproxy：mihomo 关闭 TUN，走 tproxy-port 监听，iptables/ip rule 透明劫持流量；
 * - RootEbpf：mihomo 关闭 TUN，由配置里的 ebpf listener（TC 挂载）自行重定向流量，
 *   App 侧不下发任何 netfilter 规则。
 */
class MishkaRootService : Service() {

    /**
     * ROOT 模式的子形态。Intent EXTRA_SUBMODE 取 "tun"/"tproxy"/"ebpf"；
     * 缺省（为空或未知）兜底为 Tun。
     */
    private enum class Submode(val storageValue: String, val tunMode: TunMode) {
        Tun("tun", TunMode.RootTun),
        Tproxy("tproxy", TunMode.RootTproxy),
        Ebpf("ebpf", TunMode.RootEbpf);

        companion object {
            fun from(value: String?): Submode = entries.firstOrNull { it.storageValue == value } ?: Tun
        }
    }

    // 启停链全程阻塞：su fork + waitFor、iptables 退避 sleep、递归拷贝 runtime/ 沙箱。
    // 跑在 Default 上会长时间占住数个 CPU 池线程，与 Compose 重组、导入管线抢同一批核
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runner by lazy { MihomoRunner(this) }
    private val processResolverDelegate = lazy { AndroidProcessResolver(this) }
    private val processResolver by processResolverDelegate
    private val dynamicNotification by lazy {
        DynamicNotificationManager(this, scope, MishkaApplication.instance.connectionManager)
    }

    // 取 Koin 单例而非自建：store 的内存值是权威值，自建实例读不到 UI 侧刚落的设置
    private val overrideStore: OverrideJsonStore by inject()
    private val transformWriter: ProfileTransformWriter by inject()
    private val subscriptionRepository: SubscriptionRepositoryImpl by inject()
    private var monitorJob: Job? = null
    // Tproxy 名单模式的周期 UID 重解析任务；上一次装配时的 UID 集合（仅集合变化才重装规则）
    private var tproxyUidRefreshJob: Job? = null
    private var tproxyAppliedUids: Set<Int>? = null
    private var notificationRefreshJob: Job? = null

    // 本实例启动或 attach 时记下的 runtime 代次。停机清理必须用它，不能事后读全局代次，
    // 否则会认领别的启动刚建好的沙箱。
    @Volatile
    private var runtimeEpoch: Long = 0L

    @Volatile
    private var runtimeEpochBound: Boolean = false

    private class PreparedRuntime(val job: Job, val uuid: String, val epoch: Long)

    // 最近一次全新启动 prepare 出的沙箱，按启动协程认领。见 runStartProxy / restartProxy。
    @Volatile
    private var preparedRuntime: PreparedRuntime? = null

    private enum class OpKind { Start, Restart, Stop }

    /**
     * 单个启停/重启操作的生命周期句柄。
     *
     * 所有启停/重启共享单一 [activeOp] 串行交接，避免并发跑 iptables 互抢 xtables.lock。
     * [stopStartId] 与 [closed] 同受 [opLock] 保护：被吸收的重复/空 Intent 只在操作尚未进入
     * `stopServiceQuietly` 关门前推进 [stopStartId]，防止旧 startId 或关门后被吸收的新 startId
     * 导致僵尸前台服务；被新操作取代后因 `activeOp !== op` 不再收尾。
     * [confirmedAlive] 随运行动态升格，使抢占进行中 `attachOnly`/`onlyIfAlive` 的重启能感知已确认存活的代理。
     */
    private class ActiveOp(
        val kind: OpKind,
        val attachOnly: Boolean = false,
        val onlyIfAlive: Boolean = false,
        initialStartId: Int,
    ) {
        var stopStartId: Int = initialStartId
        var closed: Boolean = false

        @Volatile
        var confirmedAlive: Boolean = when (kind) {
            OpKind.Start -> !attachOnly
            OpKind.Restart -> !onlyIfAlive
            OpKind.Stop -> false
        }

        @Volatile
        var job: Job? = null
    }

    private val opLock = Any()
    private var activeOp: ActiveOp? = null
    private var foregroundReady = false

    // onDestroy 不取消。进程已死后的回写放这里，等 processLock 时不会被 scope.cancel() 丢掉。
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val monitorLock = Any()
    private val monitorGeneration = AtomicInteger(0)

    @Volatile
    private var monitorCleanup: Job? = null

    @Volatile
    private var destroyed = false

    private var createdSerial = 0

    // 当前正在运行的 submode；由 onStartCommand 的 EXTRA_SUBMODE 设定
    @Volatile
    private var currentSubmode: Submode = Submode.Tun

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        createdSerial = bumpInstanceSerial()
        super.onCreate()
        NotificationHelper.createChannels(this)
        // Rebind the stable UID resolver port before an attach to a surviving ROOT core.
        processResolver.address
        try {
            startForeground(
                NotificationHelper.NOTIFICATION_ID_VPN,
                NotificationHelper.buildLoadingNotification(this),
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_foreground_failed, e.message ?: e.javaClass.simpleName),
                    tunMode = currentSubmode.tunMode,
                )
            )
            stopSelf()
            return
        }
        foregroundReady = true
        // 监听动态通知设置变化，实时切换通知样式
        notificationRefreshJob = scope.launch {
            ProxyServiceBridge.notificationRefresh.collect {
                val state = ProxyServiceBridge.state.value
                if (state.state == ProxyState.Running && isRootRunning(state.tunMode)) {
                    dynamicNotification.stop()
                    dynamicNotification.startOrFallbackStatic(
                        PlatformStorage(this@MishkaRootService),
                        state.tunMode,
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundReady) {
            TransitionWakeLock.releaseHandoff(intent)
            return START_NOT_STICKY
        }
        // 优先用 Intent 带的 submode；缺失时读 storage active snapshot 作兜底（stop/restart 路径）
        val requested = Submode.from(intent?.getStringExtra(EXTRA_SUBMODE))
        currentSubmode = if (intent?.hasExtra(EXTRA_SUBMODE) == true) {
            requested
        } else {
            val active = PlatformStorage(this).getString(StorageKeys.ROOT_SUBMODE_ACTIVE, "")
            Submode.from(active.ifEmpty { requested.storageValue })
        }
        try {
            when (intent?.action) {
                ACTION_START -> {
                    val subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID)
                    // attach-only：reopen 触发的重连请求，只允许重连活着的进程，禁止全新启动
                    val attachOnly = intent.getBooleanExtra(EXTRA_ATTACH_ONLY, false)
                    startProxy(subscriptionId, attachOnly, startId)
                }

                ACTION_STOP -> stopProxy(startId)
                ACTION_RESTART -> {
                    val subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID)
                    val onlyIfAlive = intent.getBooleanExtra(EXTRA_ONLY_IF_ALIVE, false)
                    restartProxy(subscriptionId, onlyIfAlive, startId)
                }

                else -> {
                    val absorbed = synchronized(opLock) {
                        val existing = activeOp?.takeIf { !it.closed && it.job?.isActive == true }
                        if (existing != null) {
                            existing.stopStartId = startId
                            true
                        } else {
                            false
                        }
                    }
                    if (!absorbed && ProxyServiceBridge.state.value.state != ProxyState.Running) {
                        // START_STICKY 重拉（intent == null）或未知 action 且无活跃任务/运行态，及时收尾避免挂空前台
                        if (stopSelfResult(startId)) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        }
                    }
                }
            }
        } finally {
            TransitionWakeLock.releaseHandoff(intent)
        }
        return START_STICKY
    }

    private fun isRootRunning(mode: TunMode): Boolean =
        mode == TunMode.RootTun || mode == TunMode.RootTproxy || mode == TunMode.RootEbpf

    /**
     * 启动代理。**幂等**：已有启动/重启协程在跑时忽略本次请求。例外：① fresh START 抢占
     * 进行中的 attach-only（后者失败只保持停止，fresh 请求要求「必须跑起来」）；② fresh START
     * 接在正在执行的 STOP 后，等其清理收敛再拉起。
     */
    private fun startProxy(
        subscriptionId: String? = null,
        attachOnly: Boolean = false,
        startId: Int = 0,
    ) {
        val op = ActiveOp(kind = OpKind.Start, attachOnly = attachOnly, initialStartId = startId)
        val inFlightOp = synchronized(opLock) {
            val existing = activeOp?.takeIf { !it.closed && it.job?.isActive == true }
            if (existing != null) {
                val absorb = when (existing.kind) {
                    OpKind.Start -> attachOnly || !existing.attachOnly
                    OpKind.Restart -> attachOnly || !existing.onlyIfAlive
                    OpKind.Stop -> attachOnly
                }
                if (absorb) {
                    existing.stopStartId = startId
                    Log.i(TAG, "${existing.kind} in progress, ignoring START (attachOnly=$attachOnly)")
                    return
                }
            }
            activeOp = op
            existing
        }
        val inFlightJob = inFlightOp?.job
        if (inFlightOp != null) {
            Log.i(TAG, "Fresh START supersedes in-flight ${inFlightOp.kind}")
            inFlightJob?.cancel()
        }
        val submode = currentSubmode
        val serial = createdSerial
        val wakeLock = TransitionWakeLock.acquire(
            this,
            WAKELOCK_TAG_START,
            TransitionWakeLock.SERVICE_START_TIMEOUT_MS,
        )
        val job = scope.launch {
            try {
                // 抢占时等被取消者收敛，避免两条协程同时跑 iptables
                inFlightJob?.join()
                if (!isCurrentInstance(serial)) return@launch
                runStartProxy(
                    subscriptionId = subscriptionId,
                    submode = submode,
                    attachOnly = attachOnly,
                    op = op,
                    alreadyCleaned = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error in ROOT startProxy", e)
                withContext(NonCancellable) {
                    runner.stop()
                    runCatching { teardownAllRootRules() }
                }
                if (!destroyed && isCurrentInstance(serial)) {
                    ProxyServiceBridge.updateState(
                        ProxyServiceStatus(
                            ProxyState.Error,
                            errorMessage = getString(R.string.error_generic_start_failed, e.describe()),
                            tunMode = submode.tunMode,
                        )
                    )
                    stopServiceQuietly(op)
                }
            }
        }
        op.job = job
        job.invokeOnCompletion { wakeLock.releaseQuietly() }
    }

    private suspend fun runStartProxy(
        subscriptionId: String?,
        submode: Submode,
        attachOnly: Boolean,
        op: ActiveOp,
        alreadyCleaned: Boolean,
    ) {
        val tunMode = submode.tunMode
        Log.i(TAG, "Starting proxy (ROOT $submode), subscription: $subscriptionId, attachOnly=$attachOnly")
        // 防御外部直拉 Service：无 config 时 mihomo 启动失败且 root 写的日志难以定位
        if (!ProfileFileOps.hasValidConfig(this@MishkaRootService, subscriptionId)) {
            Log.e(TAG, "No valid subscription config (id=$subscriptionId), aborting start")
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_no_active_profile),
                    tunMode = tunMode,
                )
            )
            stopServiceQuietly(op)
            return
        }
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(ProxyState.Starting, tunMode = tunMode),
            StartupProgress(if (attachOnly) StartupStep.Reconnecting else StartupStep.Preparing),
        )

        val storage = PlatformStorage(this@MishkaRootService)
        val tetherModeRequested = storage.getString(
            StorageKeys.ROOT_TETHER_MODE,
            RootTetherHijacker.Mode.BYPASS.storageValue,
        )
        val tetherModeActive = storage.getString(StorageKeys.ROOT_TETHER_MODE_ACTIVE, "")
        val submodeActive = storage.getString(StorageKeys.ROOT_SUBMODE_ACTIVE, "")
        val userOverride = overrideStore.load()
        val rootTunDeviceFallback = ConfigGenerator.resolveRootTunDevice(
            this@MishkaRootService,
            userOverride,
            subscriptionId,
            storage,
        )
        val attachControllerApiAddress = storage.getString(
            StorageKeys.ROOT_CONTROLLER_API_ADDRESS_ACTIVE,
            "",
        ).trim().takeIf { it.isNotEmpty() }
            ?: ConfigGenerator.apiClientAddress(ConfigGenerator.resolveExternalController(userOverride, null))

        // 1. 尝试重连已有的 mihomo 进程（app 被杀后 root 进程仍存活）
        val existingPid = storage.getString(StorageKeys.ROOT_MIHOMO_PID, "").toIntOrNull() ?: -1
        val existingSecret = storage.getString(StorageKeys.ROOT_MIHOMO_SECRET, "")
        val existingSubscriptionId = storage.getString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "").ifEmpty { null }
        val existingTunDevice = storage.getString(StorageKeys.ROOT_TUN_DEVICE_ACTIVE, "")
            .trim()
            .takeIf { it.isNotEmpty() }
            ?: ConfigGenerator.resolveRootTunDevice(userOverride, null, storage)
        // 请求的订阅与运行中的不一致时拒绝重连，走全新启动加载新 config
        val subscriptionMismatch = existingPid > 0 && subscriptionId != existingSubscriptionId
        // 用户在 app 被杀期间改过 tether mode：运行中的 mihomo 的 tproxy-port 配置已锁死，
        // 再 attach 上去 hijacker 规则会与 mihomo 实际监听状态错位（PROXY 的 TPROXY 规则
        // 指向不存在的端口 / BYPASS 下无效的 tproxy 进程）→ 拒绝 attach，走全新启动
        val tetherModeMismatch = existingPid > 0 &&
                tetherModeActive.isNotEmpty() &&
                tetherModeActive != tetherModeRequested
        // 用户在 app 被杀期间改过 submode（TUN ↔ TPROXY）：mihomo 启动参数和 iptables
        // 规则集差异巨大，无法 attach，必须 fresh restart
        val submodeMismatch = existingPid > 0 &&
                submodeActive.isNotEmpty() &&
                submodeActive != submode.storageValue
        if (subscriptionMismatch) {
            Log.i(
                TAG,
                "Existing process pid=$existingPid runs subscription=$existingSubscriptionId, requested=$subscriptionId, restarting"
            )
        }
        if (tetherModeMismatch) {
            Log.i(
                TAG,
                "Tether mode changed while app was killed (active=$tetherModeActive, requested=$tetherModeRequested), restarting"
            )
        }
        if (submodeMismatch) {
            Log.i(TAG, "Submode changed while app was killed (active=$submodeActive, requested=${submode.storageValue}), restarting")
        }
        // 旧版本的 ROOT 进程没有独立 DNS 端口，无法安全复用。
        val dnsPortMissing = existingPid > 0 &&
            storage.getString(StorageKeys.ROOT_DNS_PORT, "").toIntOrNull()?.let { it in 1..65535 } != true
        if (dnsPortMissing) {
            Log.i(TAG, "Existing ROOT process has no DNS port; cleaning up before restart")
            RootHelper.cleanupOrphanedMihomo(tunDevice = existingTunDevice)
            if (RootHelper.isAliveAsRoot(existingPid)) {
                Log.e(TAG, "Cannot stop old ROOT process pid=$existingPid")
                ProxyServiceBridge.updateState(ProxyServiceStatus(
                    ProxyState.Error, errorMessage = getString(R.string.error_start_failed), tunMode = tunMode,
                ))
                stopServiceQuietly(op)
                return
            }
            teardownActiveRootRules(storage)
            clearPersistedState(storage)
            storage.putString(StorageKeys.ROOT_LAST_STOP_CLEAN, "true")
        }
        if (existingPid > 0 && !dnsPortMissing && !subscriptionMismatch && !tetherModeMismatch && !submodeMismatch) {
            reportStartupProgress(op, StartupProgress(StartupStep.Reconnecting))
            if (runner.attachToExisting(
                    existingPid,
                    existingSecret,
                    attachControllerApiAddress,
                    subscriptionId,
                    tunDeviceName = existingTunDevice,
                )
            ) {
                op.confirmedAlive = true
                val existingStartTime =
                    storage.getString(StorageKeys.ROOT_START_TIME, "").toLongOrNull() ?: Clock.System.now().toEpochMilliseconds()
                storage.putString(StorageKeys.ROOT_TUN_DEVICE_ACTIVE, existingTunDevice)
                storage.putString(StorageKeys.ROOT_CONTROLLER_API_ADDRESS_ACTIVE, attachControllerApiAddress)
                Log.i(TAG, "Reconnected to existing mihomo: pid=$existingPid submode=${submode.storageValue}")
                // App 进程重启后内存态丢失：规则默认仍在（mihomo 进程一直活着，iptables
                // 在内核里也一直活着），无需重建。但系统重启 / 与其他代理模块共存被清过
                // 时规则会丢；attach 分支先 probe anyRulesPresent()，缺失才 re-apply。
                // ROOT_ATTACH_FORCE_REAPPLY=true 可强制 re-apply，诊断用。
                try {
                    when (submode) {
                        Submode.Tun -> {
                            runCatching {
                                ActiveProfileRuntimeConfig.updateTunValues(
                                    this@MishkaRootService,
                                    subscriptionId,
                                    mapOf("enable" to true),
                                )
                            }.onFailure { Log.w(TAG, "Unable to sync tun.enable in the active profile while attaching", it) }
                            val activeMode = RootTetherHijacker.Mode.from(tetherModeActive.ifEmpty { tetherModeRequested })
                            val tproxySupported = activeMode == RootTetherHijacker.Mode.PROXY &&
                                    RootTetherHijacker.probeTproxySupport()
                            if (shouldReapplyOnAttach(storage, RootTetherHijacker::anyRulesPresent)) {
                                applyTetherRulesActive(storage, tproxySupported)
                            }
                        }

                        Submode.Tproxy -> {
                            val appFilter = readTproxyAppFilter(storage)
                            if (shouldReapplyOnAttach(storage, RootTproxyApplier::anyRulesPresent)) {
                                applyTproxyRules(storage, appFilter)
                            }
                            scheduleTproxyUidRefresh(storage, appFilter)
                        }

                        // eBPF 重定向由 mihomo ebpf listener 自己挂 TC，App 侧无规则可补
                        Submode.Ebpf -> {}
                    }
                    applyRootDns(storage, submode)
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { runner.stop(); teardownActiveRootRules(storage) }
                    throw e
                } catch (e: Exception) {
                    failRootRouting(storage, tunMode, e, op)
                    return
                }
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(
                        ProxyState.Running,
                        secret = existingSecret,
                        externalController = attachControllerApiAddress,
                        tunMode = tunMode,
                        startTime = existingStartTime,
                        mihomoPid = runner.pid
                    )
                )
                dynamicNotification.startOrFallbackStatic(storage, tunMode)
                storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "true")
                // 重连到活着的 mihomo：它仍在 runtime/{uuid}/ 下跑，监控日志从同一目录读。
                // 代次取重连当下的值；之后的 prepare 会递增，这次监控就不能再删沙箱。
                if (subscriptionId != null) bindRuntimeEpoch(RootRuntimeCache.epochOf(subscriptionId))
                val workDir = if (subscriptionId != null) ProfileFileOps.getRuntimeDir(
                    this@MishkaRootService,
                    subscriptionId
                ) else ConfigGenerator.getWorkDir(this@MishkaRootService)
                startProcessMonitor(workDir, subscriptionId)
                return
            }
            Log.i(TAG, "Existing process pid=$existingPid failed attach verification, cleaning up")
            clearPersistedState(storage)
        }

        // attach-only 请求（app reopen 触发的重连）：没有活着的进程可重连时，
        // 绝不回退到全新启动——用户未主动请求启动，只是打开了 app。清状态、置 Stopped 后退出。
        // 设备重启 / 进程崩溃后打开 app 会走到这里，避免"未开自动重启却自动跑起来"。
        if (attachOnly) {
            // 阻塞的进程/API 探测不会响应 cancel；先让位，避免 stopSelf 杀掉接替的启动。
            if (!currentCoroutineContext().isActive) {
                Log.i(TAG, "Attach-only start superseded, leaving state to the new start")
                return
            }
            Log.i(TAG, "Attach-only reopen: no live mihomo to reconnect, staying stopped")
            RootHelper.cleanupOrphanedMihomo(
                tunDevice = existingTunDevice.takeIf { existingPid > 0 } ?: rootTunDeviceFallback
            )
            if (!teardownRootRulesOrReport(tunMode, op)) return
            currentCoroutineContext().ensureActive()
            clearPersistedState(storage)
            storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
            ProxyServiceBridge.markStopped(tunMode)
            stopServiceQuietly(op)
            return
        }

        // 2. 清理残留进程与规则。restartProxy 已完成同样工作时通过 alreadyCleaned 跳过，
        // 避免一次“热重载”连续执行两轮 pkill + 两套 netfilter teardown。
        // 监控若已离开 delay()，cancel 打断不了读日志，更停不掉已进入 NonCancellable 的回写。
        // 等它收敛后再 prepare，避免它随后 rm -rf 掉新沙箱，或 stopSelf 掉这次启动。
        if (!alreadyCleaned) {
            reportStartupProgress(op, StartupProgress(StartupStep.CleaningUp))
            joinSuperseded(supersedeMonitor())
            val previousStopClean = existingPid <= 0 &&
                    storage.getString(StorageKeys.ROOT_LAST_STOP_CLEAN, "true") == "true"
            if (!previousStopClean) {
                // pid 字段比 runner.isRunning 便宜；后者在 ROOT 下会额外 fork 一次 su 判活。
                if (runner.pid > 0) runner.stop()
                val currentTun = if (existingPid > 0) existingTunDevice else rootTunDeviceFallback
                RootHelper.cleanupOrphanedMihomo(tunDevice = currentTun)
                // 仅异常/未知前置状态执行恢复扫描；正常 stop 已清理，不再让下次 start 重复付费。
                teardownActiveRootRules(storage)
                storage.putString(StorageKeys.ROOT_LAST_STOP_CLEAN, "true")
            } else {
                Log.i(TAG, "Previous ROOT stop was clean; skipping orphan and netfilter recovery sweep")
            }
        }
        // 上次停机若没来得及回写，这里补一次；进程已在上面杀掉
        RootRuntimeCache.releaseAll(this@MishkaRootService, subscriptionRepository)

        reportStartupProgress(op, StartupProgress(StartupStep.Preparing))
        // 3. 检查 ROOT 权限（优先复用已验证缓存，避免每次启动多 fork 一次 su -c id）
        val hasRoot = storage.getString(StorageKeys.HAS_ROOT, "false") == "true" || RootHelper.hasRootAccess()
        if (!hasRoot) {
            Log.e(TAG, "Failed to obtain root access")
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(ProxyState.Error, errorMessage = getString(R.string.error_root_failed), tunMode = tunMode)
            )
            stopServiceQuietly(op)
            return
        }
        storage.putString(StorageKeys.HAS_ROOT, "true")

        // 3.3 TPROXY submode 需要内核支持 xt_TPROXY；不具备时直接失败，不做静默降级
        if (submode == Submode.Tproxy) {
            val cachedCapable = storage.getString(StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE, "") == "true"
            if (!cachedCapable && !RootTproxyApplier.probeTproxySupport()) {
                storage.putString(StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE, "false")
                Log.e(TAG, "xt_TPROXY unsupported, cannot start ROOT TPROXY mode")
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = getString(R.string.error_tproxy_unsupported), tunMode = tunMode)
                )
                stopServiceQuietly(op)
                return
            }
            storage.putString(StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE, "true")
        }

        // 在 ROOT runtime 快照前持久同步活动 profile：明文原地保留式补默认项；
        // age 密文只写 per-profile overlay，不改写 ciphertext。
        val profileModeConfig = try {
            ActiveProfileRuntimeConfig.prepare(
                this@MishkaRootService,
                subscriptionId,
                ebpfEnabled = submode == Submode.Ebpf,
                forceTunEnabled = submode == Submode.Tun,
                // TPROXY / eBPF 两个子模式都不建 sing-tun，把活动配置里的 tun 一并置 false
                forceTunDisabled = submode == Submode.Tproxy || submode == Submode.Ebpf,
                // 默认 eBPF 监听器的 IPv6 跟随系统 IPv6 开关
                systemIpv6 = SystemIpv6.isEnabled(storage),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare active profile mode config", e)
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_generic_start_failed, e.message ?: e.javaClass.simpleName),
                    tunMode = tunMode,
                )
            )
            stopServiceQuietly(op)
            return
        }

        // 系统 IPv6 开关联动活动订阅的 IPv6 开关：必须在复制到 runtime/ 之前写入，mihomo 启动时才生效
        SystemIpv6.syncConfigFile(this@MishkaRootService, SystemIpv6.isEnabled(storage), subscriptionId)

        // 3.5 准备 runtime/{uuid}/ 沙箱：从 imported/{uuid}/ 复制，mihomo 在此以 root 写入
        //     不污染 imported/，保证更新/删除始终在 app UID 下工作
        if (subscriptionId != null) {
            try {
                val epoch = RootRuntimeCache.prepare(this@MishkaRootService, subscriptionId)
                bindRuntimeEpoch(epoch)
                preparedRuntime = PreparedRuntime(currentCoroutineContext().job, subscriptionId, epoch)
            } catch (e: CancellationException) {
                // 停止抢占了启动。吞掉会发布 Error 并 stopSelf，用户点停止却看到「启动失败」
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare runtime sandbox", e)
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(
                        ProxyState.Error,
                        errorMessage = getString(R.string.error_generic_start_failed, e.message ?: e.javaClass.simpleName),
                        tunMode = tunMode,
                    )
                )
                stopServiceQuietly(op)
                return
            }
        }

        // 4. 装配 override.run.json
        // secret / external-controller 走 CLI flag 不进 JSON；配置文件解析值已在启动前优先解析
        // 仅 TUN submode 且用户选 PROXY 时才探测 xt_TPROXY 为 RootTetherHijacker 开 tproxy-port 入站；
        // 探测结果同步写入 StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE，UI 据此决定是否显示降告警
        val userWantsProxy = submode == Submode.Tun &&
                tetherModeRequested == RootTetherHijacker.Mode.PROXY.storageValue
        val tproxyForTether = if (userWantsProxy) {
            val supported = RootTetherHijacker.probeTproxySupport()
            if (!supported) Log.w(TAG, "xt_TPROXY unavailable, PROXY degraded to userspace TUN")
            storage.putString(StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE, if (supported) "true" else "false")
            supported
        } else {
            // 非 PROXY 路径不显示 TPROXY 告警；但 TPROXY submode 前面已写入探测结果，别清掉
            if (submode == Submode.Tun) {
                storage.putString(StorageKeys.ROOT_TPROXY_KERNEL_CAPABLE, "")
            }
            false
        }
        val viaProxy = storage.getString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, "true") == "true"
        val transformPlan = try {
            prepareRuntimeTransform(this@MishkaRootService, subscriptionId, subscriptionRepository, transformWriter)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare subscription transform", e)
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_generic_start_failed, e.message ?: e.javaClass.simpleName),
                    tunMode = tunMode,
                )
            )
            stopServiceQuietly(op)
            return
        }
        val profileWorkDir = subscriptionId?.let {
            ProfileFileOps.getRuntimeDir(this@MishkaRootService, it)
        } ?: ConfigGenerator.getWorkDir(this@MishkaRootService)
        val profileParameters = runCatching {
            MishkaCoreBridge.readRuntimeConfigValues(
                profileWorkDir.absolutePath,
                transformPlan.transformPath,
                transformPlan.ageSecretKey,
            )
        }.onFailure { Log.w(TAG, "Unable to inspect active profile runtime values; using plain YAML fallback", it) }
            .getOrNull()
        if (profileParameters == null && (profileModeConfig.encrypted || transformPlan.transformPath != null)) {
            val error = "Unable to inspect encrypted/transformed active profile for safe runtime overrides"
            Log.e(TAG, error)
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(ProxyState.Error, errorMessage = error, tunMode = tunMode)
            )
            stopServiceQuietly(op)
            return
        }
        val effectiveRootTproxyPort = ConfigGenerator.resolveRootTproxyPort(
            profilePort = profileParameters?.tproxyPort
                ?: if (profileParameters == null) ConfigGenerator.readSubscriptionTproxyPort(this@MishkaRootService, subscriptionId) else null,
            appPort = userOverride.tproxyPort,
        )
        val effectiveProfileListeners = profileParameters?.let {
            ActiveProfileRuntimeConfig.patchRuntimeListeners(
                it.listeners,
                ebpfEnabled = submode == Submode.Ebpf,
                systemIpv6 = SystemIpv6.isEnabled(storage),
            )
        }
        val useProfileTunDefaults = profileModeConfig.tunDefaultsInserted || profileParameters?.hasTun == false
        val profileSecret = profileParameters?.secret
            ?: if (profileParameters == null) subscriptionId?.let {
                ConfigGenerator.readSubscriptionSecret(this@MishkaRootService, it)
            } else null
        val profileController = profileParameters?.externalController
            ?: if (profileParameters == null) subscriptionId?.let {
                ConfigGenerator.readSubscriptionExternalController(this@MishkaRootService, it)
            } else null
        val secret = ConfigGenerator.resolveSecret(userOverride, profileSecret)
        val controllerBindAddress = ConfigGenerator.resolveExternalController(userOverride, profileController)
        val controllerApiAddress = ConfigGenerator.apiClientAddress(controllerBindAddress)
        val rootTunDevice = if (profileParameters != null) {
            val effectiveProfileTunDevice = profileParameters.tunDevice
                ?: if (useProfileTunDefaults) ActiveProfileRuntimeConfig.DEFAULT_TUN_DEVICE else null
            ConfigGenerator.resolveRootTunDevice(userOverride, effectiveProfileTunDevice, storage)
        } else {
            rootTunDeviceFallback
        }

        val overrideFile = RuntimeOverrideBuilder.buildAndWriteForRun(
            context = this@MishkaRootService,
            userOverride = userOverride,
            tunFd = -1,
            tunMode = submode.tunMode,
            subscriptionUpdateViaProxy = viaProxy,
            subscriptionMixedPort = transformPlan.mixedPort,
            subscriptionId = subscriptionId,
            effectiveRootTunDevice = rootTunDevice,
            tproxyForTether = tproxyForTether,
            effectiveRootTproxyPort = effectiveRootTproxyPort,
            effectiveProfileListeners = effectiveProfileListeners,
            useProfileTunDefaults = useProfileTunDefaults,
            effectiveProfileTun = profileParameters?.tun,
            preferUserTunOverrides = profileModeConfig.encrypted || transformPlan.transformPath != null,
        )

        try {
            RootDnsApplier.prepare(rootTetherInterfaces(storage))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { teardownActiveRootRules(storage) }
            throw e
        } catch (e: Exception) {
            failRootRouting(storage, tunMode, e, op)
            return
        }

        // 5. 以 root 启动 mihomo
        // 端口必须在启动前选定并持久化；attach 时复用它，否则新进程会选到另一个端口，
        // 规则 DNAT 到无人监听的端口。
        val rootDnsPort = RootDnsApplier.allocatePort()
        storage.putString(StorageKeys.ROOT_DNS_PORT, rootDnsPort.toString())
        // age 加密订阅：runtime/ 保持密文，密钥与覆写选择来自同一份 imported DB 快照。
        storage.putString(StorageKeys.ROOT_LAST_STOP_CLEAN, "false")
        reportStartupProgress(op, StartupProgress(StartupStep.StartingCore))
        val success = runner.start(
            subscriptionId = subscriptionId,
            useRoot = true,
            overrideJsonPath = overrideFile.absolutePath,
            secret = secret,
            externalControllerBindAddress = controllerBindAddress,
            tunDeviceName = rootTunDevice,
            ageSecretKey = transformPlan.ageSecretKey,
            transformPath = transformPlan.transformPath,
            preferTransformMixedPort = transformPlan.transformPath != null && viaProxy && userOverride.mixedPort == null,
            processResolverAddress = processResolver.address,
            rootDnsPort = rootDnsPort,
            onStartupProgress = { progress -> reportStartupProgress(op, progress) },
        )
        if (!success) {
            withContext(NonCancellable) { teardownActiveRootRules(storage) }
            clearPersistedState(storage)
            val errorMsg = runner.errorMessage.ifBlank { getString(R.string.error_start_failed) }
            Log.e(TAG, "Failed to start mihomo (ROOT): $errorMsg")
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(ProxyState.Error, errorMessage = errorMsg, tunMode = tunMode)
            )
            stopServiceQuietly(op)
            return
        }

        // 6. 持久化 PID、secret、启动时间、订阅 ID（用于 app 重启后重连 + 订阅一致性校验）
        val startTime = Clock.System.now().toEpochMilliseconds()
        persistState(storage, runner.secret, startTime, subscriptionId, rootTunDevice, controllerApiAddress)
        storage.putString(StorageKeys.ROOT_TPROXY_PORT_ACTIVE, effectiveRootTproxyPort.toString())
        // 保存本次启动时生效的 tether mode / submode 快照；attach 路径据此判断用户是否改过设置
        storage.putString(StorageKeys.ROOT_TETHER_MODE_ACTIVE, tetherModeRequested)
        storage.putString(StorageKeys.ROOT_SUBMODE_ACTIVE, submode.storageValue)

        // 6.5 按 submode apply 对应的 netfilter 规则集
        reportStartupProgress(op, StartupProgress(StartupStep.ApplyingRules))
        try {
            when (submode) {
                Submode.Tun -> applyTetherRules(storage, tproxyForTether)
                Submode.Tproxy -> {
                    val appFilter = RuntimeOverrideBuilder.resolveTproxyAppFilter(
                        context = this@MishkaRootService,
                        userTun = userOverride.tun,
                        profileTunElement = profileParameters?.tun,
                        preferUserTunOverrides = profileModeConfig.encrypted || transformPlan.transformPath != null,
                    )
                    persistTproxyAppFilter(storage, appFilter)
                    applyTproxyRules(storage, appFilter)
                    scheduleTproxyUidRefresh(storage, appFilter)
                }
                // eBPF 数据面由 mihomo listener 管理；DNS 控制面仍独立安装。
                Submode.Ebpf -> {}
            }
            applyRootDns(storage, submode)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runner.stop(); teardownActiveRootRules(storage) }
            throw e
        } catch (e: Exception) {
            failRootRouting(storage, tunMode, e, op)
            return
        }

        // 7. 更新状态和通知
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(
                ProxyState.Running,
                secret = runner.secret,
                externalController = controllerApiAddress,
                tunMode = tunMode,
                startTime = startTime,
                mihomoPid = runner.pid
            )
        )
        dynamicNotification.startOrFallbackStatic(storage, tunMode)
        storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "true")
        Log.i(TAG, "Proxy running (ROOT $submode)")

        val workDir = if (subscriptionId != null) ProfileFileOps.getRuntimeDir(
            this@MishkaRootService,
            subscriptionId
        ) else ConfigGenerator.getWorkDir(this@MishkaRootService)
        startProcessMonitor(workDir, subscriptionId)
    }

    private fun reportStartupProgress(op: ActiveOp, progress: StartupProgress) {
        if (destroyed || !isCurrentInstance(createdSerial)) return
        val stillActive = synchronized(opLock) { activeOp === op && !op.closed }
        if (stillActive) {
            ProxyServiceBridge.updateStartupProgress(progress)
        }
    }

    private fun rootTetherInterfaces(storage: PlatformStorage): List<String> =
        RootTetherHijacker.parseInterfaces(
            storage.getString(StorageKeys.ROOT_TETHER_IFACES, RootTetherHijacker.DEFAULT_IFACES)
        )

    /** 按 submode 安装透明 DNS 控制面。DNS hook 必须在数据转发 hook 之后兜底本机查询。 */
    private fun applyRootDns(storage: PlatformStorage, submode: Submode) {
        val port = storage.getString(StorageKeys.ROOT_DNS_PORT, "").toIntOrNull()
            ?: throw IllegalStateException("ROOT DNS port is not persisted")
        val allowed = rootTetherInterfaces(storage)
        val proxyTether = submode == Submode.Tproxy || (submode == Submode.Tun &&
            RootTetherHijacker.Mode.from(storage.getString(
                StorageKeys.ROOT_TETHER_MODE_ACTIVE, RootTetherHijacker.Mode.BYPASS.storageValue
            )) == RootTetherHijacker.Mode.PROXY)
        RootDnsApplier.apply(applicationInfo.uid, if (proxyTether) allowed else emptyList(), allowed, port)
    }

    private suspend fun failRootRouting(storage: PlatformStorage, tunMode: TunMode, error: Exception, op: ActiveOp) {
        Log.e(TAG, "Failed to install ROOT routing", error)
        withContext(NonCancellable) {
            val confirmedDead = runner.stop()
            try { teardownActiveRootRules(storage) } catch (cleanupError: Exception) {
                Log.e(TAG, "ROOT routing cleanup failed", cleanupError)
            }
            if (confirmedDead) clearPersistedState(storage)
            storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_generic_start_failed, error.describe()),
                    tunMode = tunMode,
                )
            )
            stopServiceQuietly(op)
        }
    }

    /**
     * ROOT TPROXY 规则装配。名单来自启动时写入的快照（见 [RuntimeOverrideBuilder.resolveTproxyAppFilter]），
     * 这里只把包名解析为 UID 并交给 Applier：白名单 → AllowSelected，黑名单 → DenySelected，无名单 → AllowAll。
     *
     * IPv6 注入复用 [StorageKeys.VPN_ALLOW_IPV6]，与 VPN/ROOT TUN 的 `inet6-address` 同一开关。
     * 默认 false：跳过 ip6tables / `ip -6` 规则，IPv6 出站走内核原生主路由表，避免 mihomo
     * `ipv6: false` 时 TPROXY 重定向 → 拨号失败 → App 重试紧密循环造成的 mihomo 内存增长。
     */
    private suspend fun applyTproxyRules(storage: PlatformStorage, appFilter: TproxyAppFilter) {
        val appUid = applicationInfo.uid
        val ifaces = RootTetherHijacker.parseInterfaces(
            storage.getString(StorageKeys.ROOT_TETHER_IFACES, RootTetherHijacker.DEFAULT_IFACES)
        )
        val proxyMode = when (appFilter.mode) {
            TproxyAppFilter.Mode.All -> AppProxyMode.AllowAll
            TproxyAppFilter.Mode.Include -> AppProxyMode.AllowSelected
            TproxyAppFilter.Mode.Exclude -> AppProxyMode.DenySelected
        }
        val selectedUids = resolveTproxyUids(appFilter)
        tproxyAppliedUids = selectedUids
        val ipv6Enabled = storage.getString(StorageKeys.VPN_ALLOW_IPV6, "false") == "true"
        RootTproxyApplier.apply(
            appUid,
            selectedUids,
            proxyMode,
            ifaces,
            ipv6Enabled,
            activeRootTproxyPort(storage),
        )
    }

    /** 名单包名 → UID，并按 tun.include-android-user 展开到其它安卓用户。全部应用模式不解析。 */
    private suspend fun resolveTproxyUids(appFilter: TproxyAppFilter): Set<Int> {
        if (appFilter.mode == TproxyAppFilter.Mode.All) return emptySet()
        val users = appFilter.androidUsers.toSet()
        return AppListProvider(this@MishkaRootService).resolveUids(appFilter.packages.toSet())
            .flatMapTo(linkedSetOf<Int>()) { TproxyAppFilter.expandUid(it, users) }
    }

    /** 启动时写入 Tproxy 名单快照：attach 重连与 UID 重解析沿用它，不再依赖当时的 profile。 */
    private fun persistTproxyAppFilter(storage: PlatformStorage, appFilter: TproxyAppFilter) {
        storage.putString(StorageKeys.ROOT_TPROXY_APP_MODE_ACTIVE, appFilter.mode.name)
        storage.putStringSet(StorageKeys.ROOT_TPROXY_APP_PACKAGES_ACTIVE, appFilter.packages.toSet())
        storage.putStringSet(
            StorageKeys.ROOT_TPROXY_APP_USERS_ACTIVE,
            appFilter.androidUsers.mapTo(linkedSetOf<String>()) { it.toString() },
        )
    }

    private fun readTproxyAppFilter(storage: PlatformStorage): TproxyAppFilter {
        val mode = runCatching {
            TproxyAppFilter.Mode.valueOf(storage.getString(StorageKeys.ROOT_TPROXY_APP_MODE_ACTIVE, ""))
        }.getOrNull()
        // 快照缺失（升级前启动的进程）：退回分应用代理页，与旧版行为一致
        if (mode == null) return RuntimeOverrideBuilder.resolveTproxyAppFilter(this, null, null, false)
        return TproxyAppFilter(
            mode = mode,
            packages = storage.getStringSet(StorageKeys.ROOT_TPROXY_APP_PACKAGES_ACTIVE, emptySet()).sorted(),
            androidUsers = storage.getStringSet(StorageKeys.ROOT_TPROXY_APP_USERS_ACTIVE, emptySet())
                .mapNotNull { it.toIntOrNull() }.sorted(),
        )
    }

    /**
     * 名单模式下周期重解析 UID（间隔 [TPROXY_UID_REFRESH_MS]）：应用重装会换 UID，新装的名单应用也要补进规则。
     * 只有 UID 集合变化才重装规则。停止 / 重启 / 进程死亡时由 [teardownActiveRootRules] 先取消并等待本任务，
     * 保证拆规则之后不会再被装回。
     */
    private suspend fun scheduleTproxyUidRefresh(storage: PlatformStorage, appFilter: TproxyAppFilter) {
        tproxyUidRefreshJob?.cancel()
        tproxyUidRefreshJob = null
        if (appFilter.mode == TproxyAppFilter.Mode.All) return
        // attach 路径的规则可能是上一进程装的：以当前解析结果作为基准，避免首次刷新误判为变化
        if (tproxyAppliedUids == null) tproxyAppliedUids = resolveTproxyUids(appFilter)
        tproxyUidRefreshJob = scope.launch {
            while (true) {
                delay(TPROXY_UID_REFRESH_MS)
                try {
                    if (resolveTproxyUids(appFilter) != tproxyAppliedUids) {
                        Log.i(TAG, "tproxy: 名单 UID 集合变化，重新装配规则")
                        applyTproxyRules(storage, appFilter)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "tproxy: UID 重解析失败", e)
                }
            }
        }
    }

    /**
     * Attach 路径：决定是否 re-apply 规则。默认行为——先 probe 规则是否存在，present 跳过。
     * ROOT_ATTACH_FORCE_REAPPLY=true 时强制 re-apply（诊断开关）。
     */
    private fun shouldReapplyOnAttach(storage: PlatformStorage, probe: () -> Boolean): Boolean {
        val force = storage.getString(StorageKeys.ROOT_ATTACH_FORCE_REAPPLY, "false") == "true"
        if (force) {
            Log.i(TAG, "attach: force re-apply (ROOT_ATTACH_FORCE_REAPPLY=true)")
            return true
        }
        val present = probe()
        if (present) {
            Log.i(TAG, "attach: probe found existing rules, skip re-apply")
        } else {
            Log.i(TAG, "attach: probe found rules missing, will re-apply")
        }
        return !present
    }

    /**
     * 清理所有 ROOT 模式的 netfilter 规则（两个 applier 都跑，从任意前置状态清干净，
     * 不依赖内存态 currentSubmode 的准确性）。走 NonCancellable 保证 stop/restart/死亡
     * 路径即使协程被取消也能完成清理，避免规则残留。
     */
    private suspend fun teardownAllRootRules() {
        withContext(NonCancellable) {
            // 先停周期 UID 刷新并等待其结束，否则拆完规则后它可能又把规则装回去
            tproxyUidRefreshJob?.cancelAndJoin()
            tproxyUidRefreshJob = null
            RootTetherHijacker.teardown()
            RootTproxyApplier.teardown()
            check(RootDnsApplier.teardown()) { "Failed to remove ROOT DNS routing" }
        }
    }

    /**
     * 按 [StorageKeys.ROOT_SUBMODE_ACTIVE] 快照清理当前 submode 的规则；快照缺失时回退
     * 全量清理。与 [teardownAllRootRules] 的差异：正常停机只需拆掉活动 submode 的规则。
     */
    private suspend fun teardownActiveRootRules(storage: PlatformStorage) {
        withContext(NonCancellable) {
            // 先停周期 UID 刷新并等待其结束，否则拆完规则后它可能又把规则装回去
            tproxyUidRefreshJob?.cancelAndJoin()
            tproxyUidRefreshJob = null
            when (storage.getString(StorageKeys.ROOT_SUBMODE_ACTIVE, "")) {
                Submode.Tun.storageValue -> RootTetherHijacker.teardown()
                Submode.Tproxy.storageValue -> RootTproxyApplier.teardown()
                Submode.Ebpf.storageValue -> Unit
                // Missing snapshot means an abnormal previous exit: only recovery pays for both.
                else -> {
                    RootTetherHijacker.teardown()
                    RootTproxyApplier.teardown()
                }
            }
            check(RootDnsApplier.teardown()) { "Failed to remove ROOT DNS routing" }
        }
    }

    private suspend fun teardownRootRulesOrReport(tunMode: TunMode, op: ActiveOp? = null): Boolean {
        try {
            teardownAllRootRules()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "ROOT routing cleanup failed", e)
            if (currentCoroutineContext().isActive) {
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = e.describe(), tunMode = tunMode)
                )
                stopServiceQuietly(op)
            }
            return false
        }
    }

    /**
     * 进程死亡监测。ROOT 下 `runner.isRunning` 每轮 fork 一个 su（`/proc` 是 hidepid，
     * app 读不到 root 进程），5s 是「掉线多久被发现」与「每分钟 12 次 su」之间的取舍，
     * 不是可以随手往下调的普通轮询。
     */
    private suspend fun startProcessMonitor(workDir: File, subscriptionId: String?) {
        // 旧监控可能已在 NonCancellable 的 release 里。只 cancel 会让它在新沙箱建好后补删。
        joinSuperseded(supersedeMonitor())
        val generation = monitorGeneration.get()
        val ownedEpoch = runtimeEpoch
        val watchedId = subscriptionId
        val serial = createdSerial
        monitorJob = scope.launch {
            delay(10_000)
            while (runner.isRunning) {
                delay(5_000)
            }
            // 离开 delay() 之后读日志没有挂起点。监控已被 stop/restart 接手就不要再启动清理。
            val logContent = RootHelper.readLogFile(File(workDir, "mihomo.log").absolutePath)
            if (monitorGeneration.get() != generation) return@launch
            val errorMsg = if (logContent.isNotBlank()) {
                getString(R.string.error_mihomo_start_failed, logContent)
            } else {
                getString(R.string.error_mihomo_exited)
            }
            Log.e(TAG, "mihomo process died unexpectedly (ROOT): $errorMsg")
            // 进程已死。清理放到 onDestroy 取消不了的 scope；stop/restart 仍可 cancel 等锁阶段。
            val cleanup = cleanupScope.launch {
                if (!isCurrentInstance(serial)) return@launch
                val storage = PlatformStorage(this@MishkaRootService)
                teardownActiveRootRules(storage)
                storage.putString(StorageKeys.ROOT_LAST_STOP_CLEAN, "true")
                // 被接手、换代（删除订阅、切 VPN 的 releaseAll），或已有新 Service：
                // 不要改全局状态，也不要 stopSelf 掉新沙箱。
                if (!isActive || !isCurrentInstance(serial)) return@launch
                if (watchedId != null && RootRuntimeCache.epochOf(watchedId) != ownedEpoch) return@launch
                // 先报 Error 再回写：回写要等 processLock，订阅下载可能占它几分钟，
                // 期间界面不能还显示 Running。
                clearPersistedState(storage)
                storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = errorMsg, tunMode = currentSubmode.tunMode)
                )
                dynamicNotification.stop()
                stopServiceQuietly()
                if (watchedId != null) {
                    RootRuntimeCache.release(this@MishkaRootService, watchedId, subscriptionRepository, ownedEpoch)
                }
            }
            synchronized(monitorLock) {
                if (monitorGeneration.get() != generation) {
                    cleanup.cancel()
                } else {
                    monitorCleanup = cleanup
                }
            }
            // 本协程可能已被 onDestroy cancel。这里仍要等清理结束，接手方的 join 才不会提前返回。
            withContext(NonCancellable) {
                cleanup.join()
            }
        }
    }

    private fun supersedeMonitor(): List<Job> = synchronized(monitorLock) {
        monitorGeneration.incrementAndGet()
        val jobs = listOfNotNull(monitorJob, monitorCleanup)
        monitorJob?.cancel()
        monitorCleanup?.cancel()
        monitorJob = null
        monitorCleanup = null
        jobs
    }

    private suspend fun joinSuperseded(jobs: List<Job>) {
        jobs.forEach { it.join() }
    }

    private fun isCurrentInstance(serial: Int): Boolean = instanceSerial == serial

    private fun stopServiceQuietly(op: ActiveOp? = null) {
        if (destroyed) return
        try {
            if (op != null) {
                val startId = synchronized(opLock) {
                    // 若本操作已被更新的操作取代或已关门，绝不能重复 stopSelf 或杀掉接替者
                    if (activeOp !== op || op.closed) return
                    op.closed = true
                    op.stopStartId
                }
                if (startId > 0) {
                    // 有尚未进入 onStartCommand 的更新 START/RESTART 时 stopSelfResult 返回 false，不撤前台
                    if (stopSelfResult(startId)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    return
                }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (e: Exception) {
            Log.w(TAG, "stop after destroy: ${e.message}")
        }
    }

    private fun bindRuntimeEpoch(epoch: Long) {
        runtimeEpoch = epoch
        runtimeEpochBound = true
    }

    private fun ownedRuntimeEpoch(): Long {
        if (runtimeEpochBound) return runtimeEpoch
        val id = PlatformStorage(this).getString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "")
        return if (id.isEmpty()) 0L else RootRuntimeCache.epochOf(id)
    }

    private fun persistState(
        storage: PlatformStorage,
        secret: String,
        startTime: Long,
        subscriptionId: String?,
        tunDevice: String,
        controllerApiAddress: String,
    ) {
        storage.putString(StorageKeys.ROOT_MIHOMO_PID, runner.pid.toString())
        storage.putString(StorageKeys.ROOT_MIHOMO_SECRET, secret)
        storage.putString(StorageKeys.ROOT_START_TIME, startTime.toString())
        storage.putString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, subscriptionId ?: "")
        storage.putString(StorageKeys.ROOT_TUN_DEVICE_ACTIVE, tunDevice)
        storage.putString(StorageKeys.ROOT_CONTROLLER_API_ADDRESS_ACTIVE, controllerApiAddress)
        // reopen 时据此识别设备是否重启过
        BootSession.mark(this, storage)
    }

    private fun clearPersistedState(storage: PlatformStorage) {
        storage.putString(StorageKeys.ROOT_MIHOMO_PID, "")
        storage.putString(StorageKeys.ROOT_MIHOMO_SECRET, "")
        storage.putString(StorageKeys.ROOT_START_TIME, "")
        storage.putString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "")
        storage.putString(StorageKeys.ROOT_TUN_DEVICE_ACTIVE, "")
        storage.putString(StorageKeys.ROOT_CONTROLLER_API_ADDRESS_ACTIVE, "")
        storage.putString(StorageKeys.ROOT_TPROXY_PORT_ACTIVE, "")
        BootSession.clear(storage)
        storage.putString(StorageKeys.ROOT_TETHER_MODE_ACTIVE, "")
        storage.putString(StorageKeys.ROOT_SUBMODE_ACTIVE, "")
        storage.putString(StorageKeys.ROOT_DNS_PORT, "")
    }

    /** 全新启动路径：用当前设置的 tether mode + 外部传入的 TPROXY 能力 apply 规则。 */
    private fun applyTetherRules(storage: PlatformStorage, tproxySupported: Boolean) {
        val mode = RootTetherHijacker.Mode.from(
            storage.getString(StorageKeys.ROOT_TETHER_MODE, RootTetherHijacker.Mode.BYPASS.storageValue)
        )
        val ifaces = RootTetherHijacker.parseInterfaces(
            storage.getString(StorageKeys.ROOT_TETHER_IFACES, RootTetherHijacker.DEFAULT_IFACES)
        )
        RootTetherHijacker.apply(mode, ifaces, tproxySupported, activeRootTproxyPort(storage))
    }

    /** Attach 路径：用上次启动时持久化的 active mode（与 mihomo 实际监听状态对齐）。 */
    private fun applyTetherRulesActive(storage: PlatformStorage, tproxySupported: Boolean) {
        val activeStr = storage.getString(StorageKeys.ROOT_TETHER_MODE_ACTIVE, "")
            .ifEmpty { storage.getString(StorageKeys.ROOT_TETHER_MODE, RootTetherHijacker.Mode.BYPASS.storageValue) }
        val mode = RootTetherHijacker.Mode.from(activeStr)
        val ifaces = RootTetherHijacker.parseInterfaces(
            storage.getString(StorageKeys.ROOT_TETHER_IFACES, RootTetherHijacker.DEFAULT_IFACES)
        )
        RootTetherHijacker.apply(mode, ifaces, tproxySupported, activeRootTproxyPort(storage))
    }

    private fun activeRootTproxyPort(storage: PlatformStorage): Int =
        ConfigGenerator.resolveRootTproxyPort(
            profilePort = storage.getString(StorageKeys.ROOT_TPROXY_PORT_ACTIVE, "").toIntOrNull(),
            appPort = overrideStore.load().tproxyPort,
        )

    private fun restartProxy(subscriptionId: String?, onlyIfAlive: Boolean, startId: Int) {
        Log.i(TAG, "Restarting proxy (ROOT, onlyIfAlive=$onlyIfAlive)...")
        val submode = currentSubmode
        val tunMode = submode.tunMode
        val serial = createdSerial
        val op = ActiveOp(kind = OpKind.Restart, onlyIfAlive = onlyIfAlive, initialStartId = startId)
        val inFlightOp = synchronized(opLock) {
            val existing = activeOp?.takeIf { !it.closed && it.job?.isActive == true }
            activeOp = op
            existing
        }
        val inFlightJob = inFlightOp?.job
        inFlightJob?.cancel()
        val superseded = supersedeMonitor()
        // 代次在 join 前记下。join 会等已进入 NonCancellable 的 release 跑完，不能改读它退休后的代次。
        val ownedEpoch = ownedRuntimeEpoch()
        val wakeLock = TransitionWakeLock.acquire(
            this,
            WAKELOCK_TAG_RESTART,
            TransitionWakeLock.SERVICE_START_TIMEOUT_MS,
        )
        val job = scope.launch {
            try {
                superseded.forEach { it.join() }
                inFlightJob?.join()
                if (!isCurrentInstance(serial)) return@launch
                currentCoroutineContext().ensureActive()

                // 在 join 之后再读 confirmedAlive：若被抢占的 attachOnly/onlyIfAlive 已确认过存活进程
                // （即使随后在取消清理里把旧进程停掉），这里也必须继续完成重启而非误判为已死跳过。
                val wasActiveOp = inFlightOp?.confirmedAlive == true
                val storage = PlatformStorage(this@MishkaRootService)
                val runningSubscriptionId = storage.getString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "").ifEmpty { null }
                val persistedPid = storage.getString(StorageKeys.ROOT_MIHOMO_PID, "").toIntOrNull()
                val adopted = persistedPid?.let { runner.adoptForStop(it) } == true
                val hadTrackedPid = runner.pid > 0

                if (onlyIfAlive && !wasActiveOp && !adopted && !runner.isRunning) {
                    Log.i(TAG, "Restart (onlyIfAlive) skipped: no live root mihomo found")
                    if (!teardownRootRulesOrReport(tunMode, op)) return@launch
                    // teardown 走 NonCancellable，取消后仍正常返回；收尾前必须复核活跃与实例归属
                    if (!currentCoroutineContext().isActive || !isCurrentInstance(serial)) return@launch
                    clearPersistedState(storage)
                    storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
                    if (!destroyed) {
                        ProxyServiceBridge.markStopped(tunMode)
                        stopServiceQuietly(op)
                    }
                    // 仅按 ownedEpoch 释放当前归属沙箱，绝不异步调用无代次校验的 releaseAll 误删新沙箱
                    if (runningSubscriptionId != null) {
                        cleanupScope.launch {
                            RootRuntimeCache.release(
                                this@MishkaRootService,
                                runningSubscriptionId,
                                subscriptionRepository,
                                ownedEpoch,
                            )
                        }
                    }
                    return@launch
                }
                op.confirmedAlive = true

                ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Stopping, tunMode = tunMode))
                dynamicNotification.stop()

                val prepared = preparedRuntime?.takeIf { inFlightJob != null && it.job === inFlightJob }
                val targets = buildMap {
                    runningSubscriptionId?.let { put(it, ownedEpoch) }
                    prepared?.let { put(it.uuid, it.epoch) }
                }

                val confirmedDead = runner.stop()
                if (!teardownRootRulesOrReport(tunMode, op)) return@launch
                targets.forEach { (uuid, epoch) ->
                    RootRuntimeCache.release(this@MishkaRootService, uuid, subscriptionRepository, epoch)
                }
                if (!currentCoroutineContext().isActive || !isCurrentInstance(serial)) return@launch
                if (destroyed) {
                    if (confirmedDead) {
                        clearPersistedState(storage)
                        storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
                    }
                    return@launch
                }
                clearPersistedState(storage)
                // 已在串行 IO 协程内完成停机清理，直接进入启动，避免切回 Main Looper 受后台调度阻塞，
                // 也跳过刚验证干净的重复 cleanupOrphanedMihomo 与二次 3×su teardown。
                runStartProxy(
                    subscriptionId = subscriptionId,
                    submode = submode,
                    attachOnly = false,
                    op = op,
                    alreadyCleaned = confirmedDead && hadTrackedPid,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ROOT restart failed", e)
                withContext(NonCancellable) {
                    runner.stop()
                    runCatching { teardownAllRootRules() }
                }
                if (!destroyed && isCurrentInstance(serial)) {
                    ProxyServiceBridge.updateState(
                        ProxyServiceStatus(
                            ProxyState.Error,
                            errorMessage = getString(R.string.error_generic_start_failed, e.describe()),
                            tunMode = tunMode,
                        )
                    )
                    stopServiceQuietly(op)
                }
            }
        }
        op.job = job
        job.invokeOnCompletion { wakeLock.releaseQuietly() }
    }

    private fun stopProxy(startId: Int) {
        Log.i(TAG, "Stopping proxy (ROOT)...")
        val tunMode = currentSubmode.tunMode
        val serial = createdSerial
        val op = ActiveOp(kind = OpKind.Stop, initialStartId = startId)
        val inFlightOp = synchronized(opLock) {
            val existing = activeOp?.takeIf { !it.closed && it.job?.isActive == true }
            activeOp = op
            existing
        }
        val inFlightJob = inFlightOp?.job
        inFlightJob?.cancel()
        val superseded = supersedeMonitor()
        ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Stopping, tunMode = tunMode))
        dynamicNotification.stop()
        val ownedEpoch = ownedRuntimeEpoch()
        val wakeLock = TransitionWakeLock.acquire(
            this,
            WAKELOCK_TAG_STOP,
            TransitionWakeLock.SERVICE_COMMAND_TIMEOUT_MS,
        )
        // 确认要停掉 mihomo 之后的回写挂在 cleanupScope，onDestroy 的 cancel 丢不掉。
        // mihomo 已死、规则已撤就算停完；回写要等 processLock，「停止中」不能陪着等。
        val job = cleanupScope.launch {
            try {
                superseded.forEach { it.join() }
                inFlightJob?.join()
                if (!isCurrentInstance(serial)) return@launch
                val storage = PlatformStorage(this@MishkaRootService)
                val runningSubscriptionId = storage.getString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "").ifEmpty { null }
                val prepared = preparedRuntime?.takeIf { inFlightJob != null && it.job === inFlightJob }
                val targets = buildMap {
                    runningSubscriptionId?.let { put(it, ownedEpoch) }
                    prepared?.let { put(it.uuid, it.epoch) }
                }
                // app 进程被杀后 root mihomo 仍存活，本实例的 runner 从没 start 也没 attach，
                // childPid 为空会让 stop() 整段跳过 —— 先按持久化 PID 认领，否则杀不掉还会清掉线索
                storage.getString(StorageKeys.ROOT_MIHOMO_PID, "").toIntOrNull()
                    ?.let { runner.adoptForStop(it) }
                val confirmedDead = runner.stop()
                if (!teardownRootRulesOrReport(tunMode, op)) return@launch
                // 若期间被新的 fresh START/RESTART 抢占取消，或已被新 Service 实例接管，不得覆盖状态或清持久化
                if (!currentCoroutineContext().isActive || !isCurrentInstance(serial)) return@launch
                // 没确认杀掉就保留 PID/secret 与 was-running 标记：清掉之后残留进程再也定位不到，
                // 下次 TOGGLE 还会把「有进程在跑」误判成「没在跑」而去启一个新的
                if (confirmedDead) {
                    clearPersistedState(storage)
                    storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
                }
                if (!destroyed) {
                    ProxyServiceBridge.markStopped(tunMode)
                    stopServiceQuietly(op)
                }
                // 回写缓存后再清沙箱，下轮 start 从 imported/ 复制才能跳过未过期的 HTTP 拉取。
                // 上方可能已 stopSelf，新实例的 prepare 由沙箱代次挡住，不会被这里删掉。
                targets.forEach { (uuid, epoch) ->
                    RootRuntimeCache.release(this@MishkaRootService, uuid, subscriptionRepository, epoch)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ROOT stop failed", e)
                if (!destroyed && isCurrentInstance(serial)) {
                    ProxyServiceBridge.updateState(
                        ProxyServiceStatus(ProxyState.Error, errorMessage = e.describe(), tunMode = tunMode)
                    )
                    stopServiceQuietly(op)
                }
            }        }
        op.job = job
        job.invokeOnCompletion { wakeLock.releaseQuietly() }
    }

    override fun onDestroy() {
        destroyed = true
        foregroundReady = false
        notificationRefreshJob?.cancel()
        // 只停还在轮询的监控。已经确认进程死亡的回写在 cleanupScope，不能在这里 cancel。
        // 0008：tproxy 分应用名单的 UID 周期性重解析任务同理，onDestroy 一并取消。
        tproxyUidRefreshJob?.cancel()
        monitorJob?.cancel()
        dynamicNotification.stop()
        // 注意：onDestroy 不 kill mihomo，让它继续运行以便重连。
        // 也不在主线程 join 监控：已进入 NonCancellable 的 release 会活过 scope.cancel()，
        // 由沙箱代次保证它不会删掉下一个 Service 刚 prepare 的目录。
        ProxyServiceBridge.markStoppedUnlessError(currentSubmode.tunMode)
        if (processResolverDelegate.isInitialized()) processResolver.close()
        scope.cancel()
        Log.i(TAG, "MishkaRootService destroyed")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MishkaRootService"

        @Volatile
        private var instanceSerial = 0

        private fun bumpInstanceSerial(): Int = synchronized(this) { ++instanceSerial }

        // 0008：Tproxy 分应用名单的 UID 周期重解析间隔
        private const val TPROXY_UID_REFRESH_MS = 600_000L
        const val ACTION_START = "top.yukonga.mishka.ROOT_START"
        const val ACTION_STOP = "top.yukonga.mishka.ROOT_STOP"
        const val ACTION_RESTART = "top.yukonga.mishka.ROOT_RESTART"
        const val EXTRA_SUBMODE = "submode"
        const val EXTRA_ATTACH_ONLY = "attach_only"
        const val EXTRA_ONLY_IF_ALIVE = "only_if_alive"
        private const val WAKELOCK_TAG_START = "mishka:root-start"
        private const val WAKELOCK_TAG_RESTART = "mishka:root-restart"
        private const val WAKELOCK_TAG_STOP = "mishka:root-stop"

        /** TunMode 对应的 [EXTRA_SUBMODE] 取值；VPN 模式不归本 Service 管，返回 null。 */
        fun submodeExtra(mode: TunMode): String? =
            Submode.entries.firstOrNull { it.tunMode == mode }?.storageValue
    }
}
