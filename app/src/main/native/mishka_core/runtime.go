package main

/*
#include <stdint.h>
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/metacubex/mihomo/log"

	"github.com/metacubex/mihomo/component/age"
	"github.com/metacubex/mihomo/component/geodata"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/component/updater"
	"github.com/metacubex/mihomo/config"
	Const "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/ntp/ntp"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
	"golang.org/x/sys/unix"
	"mishka_core/embedctx"
)

type vpnRequest struct {
	WorkDir            string            `json:"workDir"`
	Override           json.RawMessage   `json:"override"`
	AgeSecretKey       string            `json:"ageSecretKey"`
	ExternalController string            `json:"externalController"`
	FallbackSecret     string            `json:"fallbackSecret"`
	ProfileEgress      string            `json:"profileEgress"`
	AllowProfileLAN    bool              `json:"allowProfileLan"`
	Tun                vpnTunRequest     `json:"tun"`
	SystemDNS          []string          `json:"systemDns"`
	NetworkHandle      int64             `json:"networkHandle"`
	Selections         map[string]string `json:"selections"`
}

type vpnSession struct {
	ctx               context.Context
	cancel            context.CancelFunc
	networkVersion    uint64
	started           bool
	ready             bool
	starting          sync.WaitGroup
	once              sync.Once
	cfg               *config.Config
	applied           bool
	tun, http         io.Closer
	tunClosed         bool
	systemListener    *ownedListener
	inbounds          []profileInbound
	controller        *vpnController
	profileEgressDone <-chan struct{}
	profileEgress     string
	geo               sync.WaitGroup
}

var sessions struct {
	sync.Mutex
	current *vpnSession
}

// Reserve before queuing work: Stop can invalidate a reservation before the
// start thread reaches JNI. Kotlin waits for that thread before reserving again.
//
//export mishkaPrepareVPN
func mishkaPrepareVPN() C.int {
	sessions.Lock()
	defer sessions.Unlock()
	if sessions.current != nil {
		return 0
	}
	ctx, cancel := context.WithCancel(context.Background())
	sessions.current = &vpnSession{ctx: ctx, cancel: cancel, networkVersion: networkVersion()}
	return 1
}

//export mishkaStartVPN
func mishkaStartVPN(request *C.char, tunFD C.int, httpFD C.int, callbacks C.uintptr_t) *C.char {
	return guardString(func() string {
		sessions.Lock()
		s := sessions.current
		if s == nil || s.started || s.ctx.Err() != nil {
			sessions.Unlock()
			return "error: no pending VPN start"
		}
		s.started = true
		s.starting.Add(1)
		sessions.Unlock()
		defer func() {
			s.starting.Done()
			sessions.Lock()
			ready := s.ready
			sessions.Unlock()
			if !ready {
				s.stop()
			}
		}()
		var r vpnRequest
		if err := json.Unmarshal([]byte(C.GoString(request)), &r); err != nil {
			return "error: request: " + err.Error()
		}
		secret, err := s.start(r, int(tunFD), int(httpFD), uintptr(callbacks))
		if err != nil {
			return "error: " + err.Error()
		}
		sessions.Lock()
		defer sessions.Unlock()
		if s.ctx.Err() != nil {
			return "error: start cancelled"
		}
		result, _ := json.Marshal(struct {
			Secret            string   `json:"secret"`
			ProfileEgress     string   `json:"profileEgress,omitempty"`
			TrustCertificates []string `json:"trustCertificates,omitempty"`
		}{secret, s.profileEgress, s.cfg.TLS.CustomTrustCert})
		s.ready = true
		return string(result)
	})
}

// stopGraceBound 兜底上限：停止序列里的 Close/Wait 理论上都响应取消，但任何一处
// 卡死都不该把「停止」拖成永久挂起（曾表现为 UI 永远停在「停止中」）。TUN 在进入
// 兜底前就已关闭，兜底只做不会阻塞的簿记，保证函数必然返回。
const stopGraceBound = 15 * time.Second

//export mishkaStopVPN
func mishkaStopVPN() {
	sessions.Lock()
	s := sessions.current
	if s != nil {
		s.cancel()
	}
	sessions.Unlock()
	if s == nil {
		return
	}
	// 断流第一：cancel 后立刻关 TUN。读循环（system batchLoop / gvisor dispatch /
	// DNS 劫持）全部因 guarded 关闭错误退出，后续 Drain 不再等流量相关 goroutine；
	// 用户点停止后流量立即切断，剩余清理再慢也只是状态回落延迟。
	start := time.Now()
	if s.tun != nil && !s.tunClosed {
		s.tunClosed = true
		err := s.tun.Close()
		log.Infoln("[VPN] stop: tun closed in %v (err=%v)", time.Since(start), err)
	}
	done := make(chan struct{})
	go func() {
		s.stop()
		close(done)
	}()
	select {
	case <-done:
		log.Infoln("[VPN] stop: teardown finished in %v", time.Since(start))
	case <-time.After(stopGraceBound):
		log.Warnln("[VPN] stop did not finish in %s; forcing teardown bookkeeping (tun already closed)", stopGraceBound)
		sessions.Lock()
		if sessions.current == s {
			sessions.current = nil
		}
		sessions.Unlock()
	}
}

func (s *vpnSession) stop() {
	s.cancel()
	s.once.Do(func() {
		// 启动中的 provider 也可能在等内层连接，必须先断开再等启动返回。
		closeTrackedConnections()
		stopStage := time.Now()
		s.starting.Wait()
		if s.profileEgressDone != nil {
			<-s.profileEgressDone
		}
		if s.started {
			log.Infoln("[VPN] stop: joined start in %v", time.Since(stopStage))
			setCallbacks(nil, 0)
			tunnel.OnSuspend()
			if s.controller != nil {
				s.controller.close()
				log.Infoln("[VPN] stop: controller closed in %v", time.Since(stopStage))
			}
			if s.http != nil {
				_ = s.http.Close()
			}
			if s.systemListener != nil {
				_ = s.systemListener.Close()
			}
			if s.tun != nil && !s.tunClosed {
				s.tunClosed = true
				_ = s.tun.Close()
				log.Infoln("[VPN] stop: tun closed in %v", time.Since(stopStage))
			}
			for _, ingress := range s.inbounds {
				ingress.close()
			}
			if s.applied {
				dns.ReCreateServer("", nil, nil)
				listener.ReCreateMixed(0, tunnel.Tunnel)
				listener.ReCreateHTTP(0, tunnel.Tunnel)
				listener.ReCreateSocks(0, tunnel.Tunnel)
				ntp.ReCreateNTPService("", 0, "", nil, false)
			}
			s.geo.Wait()
			if s.cfg != nil {
				destroyProviders(s.cfg)
			}
			log.Infoln("[VPN] stop: providers destroyed in %v", time.Since(stopStage))
			embedctx.Drain()
			log.Infoln("[VPN] stop: drained in %v", time.Since(stopStage))
			inner.New(nil)
			statistic.DefaultManager.ResetStatistic()
			if s.cfg != nil {
				seen := make(map[Const.Proxy]struct{})
				closeProxy := func(p Const.Proxy) {
					if _, ok := seen[p]; !ok {
						seen[p] = struct{}{}
						_ = p.Close()
					}
				}
				for _, p := range s.cfg.Proxies {
					closeProxy(p)
				}
				for _, provider := range s.cfg.Providers {
					for _, p := range provider.Proxies() {
						closeProxy(p)
					}
				}
			}
			systemDNSState.Lock()
			if s.applied {
				resolver.StoreFakePoolState()
				resolver.ResetConnection()
			}
			resolver.WithConfigLock(func() {
				resolver.DefaultHostMapper, resolver.DefaultResolver, resolver.DirectHostResolver, resolver.ProxyServerHostResolver, resolver.DefaultService = nil, nil, nil, nil, nil
			})
			systemDNSState.initialized = false
			systemDNSState.Unlock()
			tunnel.UpdateRules(nil, nil, nil)
			tunnel.UpdateProxies(nil, nil)
			age.SetGlobalSecretKeys()
			resetProfileCache()
		}
		sessions.Lock()
		sessions.current = nil
		sessions.Unlock()
	})
}

func closeTrackedConnections() {
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool { _ = c.Close(); return true })
}

func resetProfileCache() { cachefile.Retire(); geodata.Retire() }

func (s *vpnSession) start(r vpnRequest, tunFD, httpFD int, callbacks uintptr) (string, error) {
	if tunFD < 0 || callbacks == 0 {
		return "", errors.New("missing VPN descriptor or callbacks")
	}
	// sing-tun reserves fd zero for creating a device. Normalize a valid zero
	// descriptor without touching the caller's copy.
	if tunFD == 0 {
		fd, err := unix.FcntlInt(0, unix.F_DUPFD_CLOEXEC, 3)
		if err != nil {
			return "", fmt.Errorf("duplicate TUN fd: %w", err)
		}
		defer unix.Close(fd)
		tunFD = fd
	}
	var st unix.Stat_t
	if err := unix.Fstat(tunFD, &st); err != nil || st.Mode&unix.S_IFMT != unix.S_IFCHR {
		return "", errors.New("invalid VPN TUN descriptor")
	}
	controller, err := netip.ParseAddrPort(r.ExternalController)
	if err != nil || controller.Port() == 0 || !controller.Addr().IsLoopback() {
		return "", errors.New("controller must be a numeric loopback address and port")
	}
	tunOptions, err := r.Tun.options()
	if err != nil {
		return "", err
	}
	if err := checkWorkDir(r.WorkDir); err != nil {
		return "", err
	}
	if httpFD >= 0 {
		if accepting, err := unix.GetsockoptInt(httpFD, unix.SOL_SOCKET, unix.SO_ACCEPTCONN); err != nil || accepting == 0 {
			return "", errors.New("system HTTP fd is not listening")
		}
		dup, err := unix.FcntlInt(uintptr(httpFD), unix.F_DUPFD_CLOEXEC, 3)
		if err != nil {
			return "", fmt.Errorf("duplicate system HTTP fd: %w", err)
		}
		l, err := takeVPNHTTPListener(dup)
		if err != nil {
			return "", err
		}
		s.systemListener = ownListener(l)
	}
	installPlatformHooks()
	setCallbacks(s.ctx, callbacks)
	embedctx.Set(s.ctx)
	defer embedctx.StartReporting(reportStartup)()
	if err := updateNetwork(r.SystemDNS, r.NetworkHandle, &s.networkVersion); err != nil {
		return "", err
	}
	Const.SetHomeDir(r.WorkDir)
	configPath := filepath.Join(r.WorkDir, "config.yaml")
	Const.SetConfig(configPath)
	if r.AgeSecretKey != "" {
		age.SetGlobalSecretKeys(r.AgeSecretKey)
	}
	embedctx.ReportStartup(embedctx.ParsingConfig, "", 0, 0)
	data, err := readProfileConfig(configPath, r.AgeSecretKey)
	if err != nil {
		return "", err
	}
	raw, err := compileRaw(data, r.Override, r.WorkDir)
	if err != nil {
		return "", fmt.Errorf("compile: %w", err)
	}
	raw.ExternalController = controller.String()
	// 对齐上游主线语义：用户没配 secret 时控制器不做鉴权（main 只在显式配置时才
	// hub.WithSecret）。fork 曾强制注入随机兜底密钥，但密钥不展示给用户，外部面板
	// 的 setup 无从通过；Android 上监听地址默认 127.0.0.1，风险面与上游一致，交由
	// 用户在「外部控制」里自行权衡（配置了 secret 即恢复鉴权）。
	if raw.Secret == "" {
		raw.Secret = r.FallbackSecret
	}
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	if cachefile.Cache().DB == nil {
		return "", errors.New("open profile cache.db failed")
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		return "", fmt.Errorf("parse config: %w", err)
	}
	s.cfg = cfg
	tunOptions(cfg)
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	if err = s.applyConfig(cfg, r.Selections); err != nil {
		return "", err
	}
	if err = s.ctx.Err(); err != nil {
		return "", err
	}
	ports := listener.GetPorts()
	if ports.MixedPort != raw.MixedPort || ports.Port != raw.Port || ports.SocksPort != raw.SocksPort {
		return "", errors.New("bind configured proxy port failed")
	}
	embedctx.ReportStartup(embedctx.StartingListeners, "", 0, 0)
	opts := cfg.General.Tun
	opts.Enable, opts.FileDescriptor = true, tunFD
	tun, err := sing_tun.New(opts, tunnel.Tunnel)
	if err != nil {
		return "", fmt.Errorf("start TUN: %w", err)
	}
	s.tun = tun
	if s.systemListener != nil {
		h, err := startVPNHTTPListener(s.systemListener, tunnel.Tunnel)
		if err != nil {
			return "", err
		}
		s.http = h
	}
	l, err := net.Listen("tcp", controller.String())
	if err != nil {
		return "", fmt.Errorf("bind controller: %w", err)
	}
	route.SetEmbedMode(true)
	// 本地面板：宿主控制器挂 /ui（静态文件由内核启动时按 external-ui-url 自动下载）。
	s.controller = serveController(s.ctx, l, raw.Secret, route.Cors(cfg.Controller.Cors), Const.Path.Resolve("ui"))
	if err := s.controller.authenticate(s.ctx, raw.Secret); err != nil {
		return "", fmt.Errorf("controller readiness: %w", err)
	}
	// Reserve all host-owned ports before any optional profile listener can bind.
	s.startProfileInbounds(cfg, r.AllowProfileLAN)
	s.prepareProfileEgress(r.ProfileEgress)
	if updater.GeoAutoUpdate() {
		s.geo.Add(1)
		go func() { defer s.geo.Done(); updater.RunGeoUpdater(s.ctx) }()
	}
	// 面板补拉：ApplyConfigForVPN 内的同步下载可能因启动期网络未就绪或镜像抖动
	// 失败（仅记日志、不影响内核）；这里异步重试直到 ui/ 目录非空或会话结束。
	go s.ensureDashboardUI()
	return raw.Secret, nil
}

// ensureDashboardUI 轮询补拉本地面板。AutoDownloadUI 对目录非空幂等跳过；
// 后半程换直连 github 源（release 归档路径），覆盖 gh-proxy 镜像不可达的环境。
func (s *vpnSession) ensureDashboardUI() {
	const directUIURL = "https://github.com/Zephyruso/zashboard/archive/refs/heads/gh-pages-no-fonts.zip"
	uiDir := Const.Path.Resolve("ui")
	for attempt := 0; attempt < 6; attempt++ {
		select {
		case <-s.ctx.Done():
			return
		case <-time.After(time.Duration(attempt+1) * 10 * time.Second):
		}
		if entries, err := os.ReadDir(uiDir); err == nil && len(entries) > 0 {
			return
		}
		target := updater.DefaultUiUpdater
		if attempt >= 3 {
			target = updater.NewUiUpdater("ui", directUIURL, "")
		}
		if target != nil {
			target.AutoDownloadUI()
		}
	}
}

func (s *vpnSession) applyConfig(cfg *config.Config, selections map[string]string) error {
	s.applied = true
	return executor.ApplyConfigForVPN(cfg, true, selections)
}

func (s *vpnSession) prepareProfileEgress(name string) {
	if err := s.startProfileEgress(name); err != nil {
		log.Warnln("Profile egress unavailable: %v", err)
		return
	}
	s.profileEgress = name
}
