package server

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestSameOriginBlocksCrossSitePosts(t *testing.T) {
	ok := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(200) })
	h := sameOrigin(ok)
	cases := []struct {
		method, path, origin string
		want                 int
	}{
		{"POST", "/api/settings", "http://evil.example", 403},
		{"PUT", "/api/settings", "null", 403},
		{"POST", "/api/send", "http://127.0.0.1:7070", 200}, // Ferry's own page
		{"POST", "/api/send", "", 200},                      // CLI, other devices, Android app
		{"GET", "/api/inbox", "http://evil.example", 200},   // reads are protected by the browser
	}
	for _, c := range cases {
		r := httptest.NewRequest(c.method, "http://127.0.0.1:7070"+c.path, strings.NewReader("{}"))
		if c.origin != "" {
			r.Header.Set("Origin", c.origin)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != c.want {
			t.Errorf("%s %s origin=%q: got %d, want %d", c.method, c.path, c.origin, w.Code, c.want)
		}
	}
}

func TestCleanOfferFilesStripsTraversal(t *testing.T) {
	o := Offer{Files: []File{
		{ID: "f0", Name: "../../.bashrc", Size: 5},
		{ID: "f1", Name: "x/../../Ferry-evil/a", Size: -3},
		{ID: "f2", Name: `..\..\win.ini`, Size: 1},
	}}
	cleanOfferFiles(&o)
	for _, f := range o.Files {
		if strings.Contains(f.Name, "..") || strings.HasPrefix(f.Name, "/") {
			t.Errorf("unsafe name kept: %q", f.Name)
		}
		if f.Size < 0 {
			t.Errorf("negative size kept for %q", f.Name)
		}
	}
	if o.Size != 6 || o.Count != 3 {
		t.Errorf("size/count not recomputed: %d/%d", o.Size, o.Count)
	}
}

func TestSaveDirContainment(t *testing.T) {
	// The check used by saveOffer: a sibling folder that shares the prefix must not pass.
	inside := func(dir, dst string) bool {
		r, err := filepath.Rel(dir, dst)
		return err == nil && r != "." && r != ".." && !strings.HasPrefix(r, ".."+string(filepath.Separator)) && !filepath.IsAbs(r)
	}
	dir := filepath.FromSlash("/home/u/Downloads/Ferry")
	if inside(dir, filepath.FromSlash("/home/u/Downloads/Ferry-evil/a")) {
		t.Error("sibling folder with the same prefix was accepted")
	}
	if !inside(dir, filepath.FromSlash("/home/u/Downloads/Ferry/photos/a.jpg")) {
		t.Error("a file inside the save folder was rejected")
	}
}
