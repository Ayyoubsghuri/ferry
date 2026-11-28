package server

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Touch to send: two phones touch, the sending phone reads the other over NFC and gets
// its Ferry ID, addresses, key fingerprint and a one-time tap token. The token proves the
// phones were physically together, so the receiver takes that one transfer without asking.

const tapLife = 90 * time.Second

type tapTokens struct {
	mu sync.Mutex
	m  map[string]time.Time
}

func (t *tapTokens) issue() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.m == nil {
		t.m = map[string]time.Time{}
	}
	now := time.Now()
	for k, exp := range t.m {
		if now.After(exp) {
			delete(t.m, k)
		}
	}
	tok := randomToken(16)
	t.m[tok] = now.Add(tapLife)
	return tok
}

// use consumes a token; each tap allows exactly one transfer.
func (t *tapTokens) use(tok string) bool {
	if tok == "" {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	exp, ok := t.m[tok]
	delete(t.m, tok)
	return ok && time.Now().Before(exp)
}

var taps tapTokens

// handleTapArm is called by this phone's NFC service when another phone touches it.
// Only this device itself may call it (owner-only).
func (s *Server) handleTapArm(w http.ResponseWriter, r *http.Request) {
	if !s.settings.Get().AllowNearby {
		jsonErr(w, http.StatusForbidden, "Only paired devices may send here")
		return
	}
	writeJSON(w, 200, map[string]any{
		"v": 1, "id": s.me.ID, "name": s.me.Name, "platform": s.me.Platform,
		"port": s.port, "fp": s.me.FP, "ips": s.LANIPs(), "tap": taps.issue(),
	})
}

// handleTapPeer adds the phone just touched as a nearby device, after checking that it
// answers on one of its addresses with the identity it gave over NFC.
func (s *Server) handleTapPeer(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ID       string   `json:"id"`
		Name     string   `json:"name"`
		Platform string   `json:"platform"`
		Port     int      `json:"port"`
		FP       string   `json:"fp"`
		IPs      []string `json:"ips"`
	}
	if json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req) != nil || req.ID == "" || req.Port <= 0 || req.Port > 65535 {
		jsonErr(w, 400, "Invalid request")
		return
	}
	if p := s.disc.Find(req.ID); p != nil {
		writeJSON(w, 200, p)
		return
	}
	if len(req.IPs) > 8 {
		req.IPs = req.IPs[:8]
	}
	type hit struct{ p PeerInfo }
	found := make(chan hit, len(req.IPs))
	var wg sync.WaitGroup
	for _, ip := range req.IPs {
		pip := net.ParseIP(ip)
		if pip == nil || !(pip.IsPrivate() || pip.IsLinkLocalUnicast()) {
			continue // only addresses on the local network
		}
		wg.Add(1)
		go func(ip string) {
			defer wg.Done()
			base := baseURL(ip, req.Port)
			client := insecureClient
			if req.FP != "" {
				client = pinnedClient(strings.ToLower(req.FP), false)
			}
			resp, err := client.Get(base + "/api/info")
			if err != nil {
				return
			}
			defer resp.Body.Close()
			var info struct{ App, ID, Name, Platform, FP string }
			if json.NewDecoder(io.LimitReader(resp.Body, 1<<16)).Decode(&info) != nil || info.App != "ferry" || info.ID != req.ID {
				return
			}
			found <- hit{PeerInfo{ID: info.ID, Name: info.Name, Platform: info.Platform, FP: info.FP, URL: base, LastSeen: time.Now()}}
		}(ip)
	}
	go func() { wg.Wait(); close(found) }()
	h, ok := <-found
	if !ok {
		jsonErr(w, http.StatusBadGateway, "Can't reach "+trim(req.Name, 60)+". Make sure both phones are on the same Wi-Fi.")
		return
	}
	s.disc.add(h.p)
	writeJSON(w, 200, h.p)
}

func (d *Discovery) add(p PeerInfo) {
	d.mu.Lock()
	pp := p
	d.peers[p.ID] = &pp
	d.mu.Unlock()
}
