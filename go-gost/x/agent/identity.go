package agent

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type Protocols struct {
	HTTP  int `json:"http"`
	TLS   int `json:"tls"`
	Socks int `json:"socks"`
}

func (p Protocols) Valid() bool {
	return p.HTTP >= 0 && p.HTTP <= 1 && p.TLS >= 0 && p.TLS <= 1 && p.Socks >= 0 && p.Socks <= 1
}

type Endpoint struct {
	ID          int64  `json:"nodeId"`
	Address     string `json:"addr"`
	CA          []byte `json:"ca"`
	Fingerprint string `json:"fingerprint"`
}

type identity struct {
	Endpoint
	Protocols
	Key         []byte `json:"key"`
	Certificate []byte `json:"certificate"`
	InstallID   string `json:"installId"`
}

type Client struct {
	path    string
	mu      sync.Mutex
	config  identity
	current atomic.Pointer[tls.Certificate]
	roots   *x509.CertPool
	http    *http.Client
	rotated chan struct{}
}

func digest(value []byte) string {
	h := sha256.Sum256(value)
	return hex.EncodeToString(h[:])
}

func (ep Endpoint) trust() (*x509.CertPool, error) {
	u, err := url.Parse("https://" + ep.Address)
	if err != nil || u.Host != ep.Address || u.User != nil || ep.ID < 1 {
		return nil, errors.New("无效的节点接入地址或节点 ID")
	}
	host, p, err := net.SplitHostPort(u.Host)
	port, e := strconv.Atoi(p)
	if err != nil || host == "" || e != nil || port < 1 || port > 65535 {
		return nil, errors.New("节点地址必须包含主机和端口")
	}
	if digest(ep.CA) != ep.Fingerprint {
		return nil, errors.New("节点 CA 指纹校验失败")
	}
	ca, err := x509.ParseCertificate(ep.CA)
	if err != nil || !ca.IsCA || time.Now().Before(ca.NotBefore) || time.Now().After(ca.NotAfter) {
		return nil, errors.New("无效或已过期的节点 CA")
	}
	roots := x509.NewCertPool()
	roots.AddCert(ca)
	return roots, nil
}

func AtomicWrite(path string, data []byte) error {
	f, err := os.CreateTemp(filepath.Dir(path), ".flit-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}

func readConfig(path string, out any) error {
	file, err := os.Open(path)
	if err != nil {
		return err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, 65537))
	if err != nil {
		return err
	}
	if len(data) > 65536 {
		return errors.New("节点身份文件过大")
	}
	return json.Unmarshal(data, out)
}

func (v identity) save(path string) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	return AtomicWrite(path, data)
}

func (c *Client) TLSConfig() *tls.Config {
	return &tls.Config{
		MinVersion: tls.VersionTLS13, RootCAs: c.roots, ServerName: "agent.flit.internal",
		GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
			cert := c.current.Load()
			if cert == nil {
				return &tls.Certificate{}, nil
			}
			return cert, nil
		},
	}
}

func newClient(path string, cfg identity) (*Client, error) {
	roots, err := cfg.trust()
	if err != nil {
		return nil, err
	}
	if !cfg.Protocols.Valid() {
		return nil, errors.New("节点协议开关无效")
	}
	c := &Client{path: path, config: cfg, roots: roots, rotated: make(chan struct{}, 1)}
	c.http = &http.Client{
		Timeout:       10 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Transport: &http.Transport{
			TLSClientConfig:        c.TLSConfig(),
			TLSHandshakeTimeout:    6 * time.Second,
			MaxIdleConns:           8,
			MaxConnsPerHost:        16,
			IdleConnTimeout:        30 * time.Second,
			MaxResponseHeaderBytes: 8192,
		},
	}
	return c, nil
}

func (c *Client) certificate(der []byte) (*tls.Certificate, error) {
	key, err := x509.ParseECPrivateKey(c.config.Key)
	if err != nil {
		return nil, err
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	if !key.PublicKey.Equal(cert.PublicKey) || cert.Subject.CommonName != fmt.Sprintf("node-%d", c.config.ID) || cert.IsCA {
		return nil, errors.New("节点证书与本机私钥或节点 ID 不匹配")
	}
	if _, err = cert.Verify(x509.VerifyOptions{Roots: c.roots, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}}); err != nil {
		return nil, err
	}
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: cert}, nil
}

func Open(path string) (*Client, error) {
	var cfg identity
	if err := readConfig(path, &cfg); err != nil {
		return nil, err
	}
	if cfg.ID == 0 {
		return nil, errors.New("旧版配置需要先使用面板生成的迁移命令")
	}
	c, err := newClient(path, cfg)
	if err != nil {
		return nil, err
	}
	cert, err := c.certificate(cfg.Certificate)
	if err != nil {
		return nil, err
	}
	c.current.Store(cert)
	return c, nil
}

func Enroll(ctx context.Context, in io.Reader, previous, target, pinnedCA string) error {
	var grant struct {
		Endpoint
		Token    string `json:"token"`
		Previous string `json:"previous"`
	}
	data, err := io.ReadAll(io.LimitReader(in, 16385))
	if err != nil || len(data) > 16384 {
		return errors.New("安装凭据读取失败")
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(data)))
	if err != nil || json.Unmarshal(raw, &grant) != nil || len(grant.Token) != 43 {
		return errors.New("安装凭据格式无效，请重新复制完整的安装命令")
	}
	if pinnedCA != "" && pinnedCA != grant.Fingerprint {
		return errors.New("安装命令和注册凭据的 CA 指纹不一致")
	}
	var prior struct {
		identity
		Secret string `json:"secret"`
	}
	if previous != "" {
		if err = readConfig(previous, &prior); err != nil {
			return fmt.Errorf("旧配置读取失败: %w", err)
		}
		if prior.ID != 0 {
			if prior.ID != grant.ID || prior.Fingerprint != grant.Fingerprint {
				return errors.New("当前节点或面板 CA 不匹配，已停止迁移")
			}
			if prior.InstallID == digest(raw) {
				current, err := Open(previous)
				if err != nil {
					return err
				}
				defer current.Close()
				if state, err := current.Check(ctx); err != nil || state != "active" {
					return errors.New("上次安装尚未完成，或证书已失效，请重新生成安装命令")
				}
				return prior.identity.save(target)
			}
		} else if prior.Secret == "" || digest([]byte(prior.Secret)) != grant.Previous {
			return errors.New("安装命令与本机旧节点不匹配，已停止迁移")
		}
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return err
	}
	private, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return err
	}
	c, err := newClient(target, identity{Endpoint: grant.Endpoint, Key: private, Protocols: prior.Protocols, InstallID: digest(raw)})
	if err != nil {
		return err
	}
	defer c.Close()
	if err = c.requestCertificate(ctx, grant.Token); err != nil {
		return err
	}
	status, err := c.Check(ctx)
	if err != nil {
		return err
	}
	if status != "pending" {
		return errors.New("注册状态异常")
	}
	return nil
}

func (c *Client) requestCertificate(ctx context.Context, token string) error {
	key, err := x509.ParseECPrivateKey(c.config.Key)
	if err != nil {
		return err
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{}, key)
	if err != nil {
		return err
	}
	path := "/agent/renew"
	if token != "" {
		path = "/agent/enroll"
	}
	der, err := c.post(ctx, path, "application/pkcs10", csr, token)
	if err != nil {
		return err
	}
	cert, err := c.certificate(der)
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	next := c.config
	next.Certificate = der
	if err = next.save(c.path); err != nil {
		return err
	}
	c.config.Certificate = der
	c.current.Store(cert)
	c.http.CloseIdleConnections()
	return nil
}

func (c *Client) post(ctx context.Context, path, contentType string, body []byte, token string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://"+c.config.Address+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", contentType)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("X-Flit-Node", strconv.FormatInt(c.config.ID, 10))
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("%s 返回 HTTP %d", path, resp.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 8193))
	if err != nil {
		return nil, err
	}
	if len(b) > 8192 {
		return nil, errors.New("面板响应过大")
	}
	return b, nil
}

func (c *Client) Check(ctx context.Context) (string, error) {
	status, err := c.post(ctx, "/agent/check", "application/octet-stream", nil, "")
	if err != nil {
		return "", err
	}
	if string(status) != "pending" && string(status) != "active" {
		return "", errors.New("未知节点状态")
	}
	return string(status), nil
}

func (c *Client) ReportTraffic(ctx context.Context, data []byte) (string, error) {
	response, err := c.post(ctx, "/flow/upload", "application/json", data, "")
	if err != nil {
		return "", err
	}
	if string(response) == "ok" {
		return "", nil
	}
	if cursor, ok := strings.CutPrefix(string(response), "sync:"); ok && len(cursor) == 32 {
		if _, err := hex.DecodeString(cursor); err == nil {
			return cursor, nil
		}
	}
	return "", errors.New("面板未确认流量")
}

func (c *Client) ReportConfig(ctx context.Context, data []byte) error {
	response, err := c.post(ctx, "/flow/config", "application/json", data, "")
	if err != nil {
		return err
	}
	if string(response) != "ok" {
		return errors.New("面板未确认配置")
	}
	return nil
}

func (c *Client) Close()                   { c.http.CloseIdleConnections() }
func (c *Client) Address() string          { return c.config.Address }
func (c *Client) Rotated() <-chan struct{} { return c.rotated }

func (c *Client) Protocols() Protocols {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.config.Protocols
}

func (c *Client) SetProtocols(flags Protocols) error {
	if !flags.Valid() {
		return errors.New("协议开关必须是 0 或 1")
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	next := c.config
	next.Protocols = flags
	if err := next.save(c.path); err != nil {
		return err
	}
	c.config.Protocols = flags
	return nil
}

func (c *Client) Renew(ctx context.Context) error { return c.requestCertificate(ctx, "") }

func (c *Client) Maintain(ctx context.Context) {
	ticker := time.NewTicker(6 * time.Hour)
	defer ticker.Stop()
	for {
		leaf := c.current.Load().Leaf
		if time.Until(leaf.NotAfter) < 30*24*time.Hour || leaf.VerifyHostname(relayName) != nil {
			if err := c.requestCertificate(ctx, ""); err != nil {
				fmt.Fprintf(os.Stderr, "节点证书续期失败: %v\n", err)
			} else {
				select {
				case c.rotated <- struct{}{}:
				default:
				}
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
