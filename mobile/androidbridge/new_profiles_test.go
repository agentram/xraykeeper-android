package androidbridge

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"fmt"
	"math/big"
	"strings"
	"testing"
	"time"

	"xraykeeper/internal/model"
)

// The links of Core releases after the pinned one, written here by hand.
func xhttpRealityLink(host string, port int, key string) string {
	return fmt.Sprintf("vless://%s@%s:%d?encryption=none&fp=chrome&mode=auto&path=%%2F&pbk=%s"+
		"&security=reality&sid=ab0123456789abcd&sni=example.com&type=xhttp#Example", xhttpTestID, host, port, key)
}

func hysteriaLink(host string, port int) string {
	return fmt.Sprintf("hysteria2://%s@%s:%d/?alpn=h3&sni=vpn.example.com#Example", xhttpTestID, host, port)
}

const hysteriaMask = "synthetic-mask-value"

func hiddenHysteriaLink(host string, port int) string {
	return strings.Replace(hysteriaLink(host, port), "#Example", "&obfs=salamander&obfs-password="+hysteriaMask+"#Example", 1)
}

// testCertificate returns a self-signed certificate and its key as lines of PEM.
func testCertificate(t *testing.T, name string) (certificate, privateKey []string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: name}, DNSNames: []string{name},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	lines := func(kind string, der []byte) []string {
		return strings.Split(strings.TrimSpace(string(pem.EncodeToMemory(&pem.Block{Type: kind, Bytes: der}))), "\n")
	}
	return lines("CERTIFICATE", der), lines("PRIVATE KEY", raw)
}

func TestXHTTPRealityImports(t *testing.T) {
	key := base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv"))
	link := xhttpRealityLink("vpn.example.com", 443, key)
	item, _ := parseLink(link)
	if item.Issue != "" || item.Transport != transportXHTTPReality || item.ID == "" || item.Link != link {
		t.Fatalf("rejected: %+v", item)
	}
	for name, change := range map[string][2]string{
		"flow":        {"mode=auto", "mode=auto&flow=xtls-rprx-vision"},
		"no key":      {"&pbk=" + key, ""},
		"broken key":  {key, "broken"},
		"no path":     {"&path=%2F", ""},
		"unknown":     {"mode=auto", "mode=auto&extra=1"},
		"other modes": {"mode=auto", "mode=grpc"},
	} {
		if got, _ := parseLink(strings.Replace(link, change[0], change[1], 1)); got.Issue == "" || got.Link != "" {
			t.Errorf("%s accepted: %+v", name, got)
		}
	}
}

func TestHysteria2Imports(t *testing.T) {
	link := hysteriaLink("vpn.example.com", 443)
	item, _ := parseLink(link)
	if item.Issue != "" || item.Transport != transportHysteria2 || item.ID == "" || item.Link != link {
		t.Fatalf("rejected: %+v", item)
	}
	short, _ := parseLink(strings.Replace(strings.Replace(link, "hysteria2:", "hy2:", 1), "443/?", "443?", 1))
	if short.ID != item.ID {
		t.Fatal("the same connection has two identities")
	}
}

func TestHiddenHysteria2Imports(t *testing.T) {
	plain, _ := parseLink(hysteriaLink("vpn.example.com", 443))
	link := hiddenHysteriaLink("vpn.example.com", 443)
	item, cfg := parseLink(link)
	if item.Issue != "" || item.Transport != transportHysteria2 || item.Link != link || item.ID == "" || item.ID == plain.ID {
		t.Fatalf("rejected or taken for the open one: %+v", item)
	}
	raw, err := cfg.JSON()
	if err != nil || !strings.Contains(string(raw), hysteriaMask) {
		t.Fatalf("the engine does not get the password: %v", err)
	}
	other, _ := parseLink(strings.Replace(link, hysteriaMask, "another-password", 1))
	if other.ID == item.ID {
		t.Fatal("a new password keeps the identity, so the old one would stay in use")
	}
	if text := newRedactor("").text("cannot open " + link); strings.Contains(text, hysteriaMask) {
		t.Errorf("the link is not redacted: %s", text)
	}
	if text := newRedactor(link).text("wrong password " + hysteriaMask); strings.Contains(text, hysteriaMask) {
		t.Errorf("the password is not redacted: %s", text)
	}
	coded := strings.Replace(link, hysteriaMask, "pass%2Bword|1", 1)
	if item, _ := parseLink(coded); item.Issue != "" {
		t.Errorf("a password with other characters: %+v", item)
	}
	for _, form := range []string{"pass%2Bword|1", "pass+word|1"} {
		if text := newRedactor(coded).text("wrong password " + form); strings.Contains(text, "word|1") {
			t.Errorf("the password is not redacted: %s", text)
		}
	}
	if text := newRedactor(link).text("salamander"); text != "salamander" {
		t.Errorf("the name of the obfuscation is gone: %s", text)
	}
}

func TestForeignHysteria2IsSkippedAndOwnIsChecked(t *testing.T) {
	link := hysteriaLink("vpn.example.com", 443)
	for name, tc := range map[string]struct{ old, new, want string }{
		"password":            {xhttpTestID, "secret", "unsupported_profile"},
		"password of 32 hex":  {xhttpTestID, strings.ReplaceAll(xhttpTestID, "-", ""), "unsupported_profile"},
		"password, no port":   {xhttpTestID + "@vpn.example.com:443", "secret@vpn.example.com", "unsupported_profile"},
		"no authentication":   {xhttpTestID + "@", "", "unsupported_profile"},
		"empty user":          {xhttpTestID, "", "unsupported_profile"},
		"password, spaces":    {xhttpTestID + "@vpn.example.com:443/?alpn=h3&sni=vpn.example.com#Example", "secret@vpn.example.com:443#Hong Kong 01", "unsupported_profile"},
		"password, long":      {xhttpTestID, strings.Repeat("s", maxLinkBytes), "unsupported_profile"},
		"password, bad host":  {xhttpTestID + "@vpn.example.com", "secret@-", "unsupported_profile"},
		"obfuscation, spaces": {"#Example", "&obfs=salamander#Hong Kong 01", "unsupported_profile"},
		"user and password":   {xhttpTestID, xhttpTestID + ":secret", "unsupported_profile"},
		"other obfuscation":   {"alpn=h3", "alpn=h3&obfs=gecko&obfs-password=x", "unsupported_profile"},
		"no password":         {"alpn=h3", "alpn=h3&obfs=salamander", "unsupported_profile"},
		"only a password":     {"alpn=h3", "alpn=h3&obfs-password=x", "unsupported_profile"},
		"two passwords":       {"alpn=h3", "alpn=h3&obfs=salamander&obfs-password=first&obfs-password=second", "unsupported_profile"},
		"short password":      {"alpn=h3", "alpn=h3&obfs=salamander&obfs-password=abc", "unsupported_profile"},
		"a word as password":  {"alpn=h3", "alpn=h3&obfs=salamander&obfs-password=none", "unsupported_profile"},
		"broken password":     {"alpn=h3", "alpn=h3&obfs=salamander&obfs-password=secret%FF", "unsupported_profile"},
		"unreadable password": {"alpn=h3", "alpn=h3&obfs-password=secret%ZZ", "unsupported_profile"},
		"semicolon":           {"alpn=h3", "alpn=h3&obfs=salamander;obfs-password=secret", "unsupported_profile"},
		"hidden, no port":     {":443/?alpn=h3", "/?alpn=h3&obfs=salamander&obfs-password=secret", "unsupported_profile"},
		"hidden, address":     {"sni=vpn.example.com", "sni=203.0.113.10&obfs=salamander&obfs-password=secret", "unsupported_profile"},
		"unchecked":           {"alpn=h3", "alpn=h3&insecure=1", "unsupported_profile"},
		"several ports":       {":443", ":443,5000-6000", "unsupported_profile"},
		"no port":             {":443", "", "invalid_profile"},
		"spaces":              {"#Example", "#Hong Kong 01", "invalid_profile"},
		"long":                {"#Example", "#" + strings.Repeat("s", maxLinkBytes), "invalid_profile"},
		"repeated parameter":  {"alpn=h3", "alpn=h3&alpn=h3", "invalid_profile"},
		"address as the name": {"sni=vpn.example.com", "sni=203.0.113.10", "invalid_profile"},
	} {
		if got, _ := parseLink(strings.Replace(link, tc.old, tc.new, 1)); got.Issue != tc.want || got.Link != "" {
			t.Errorf("%s: %+v, want %s", name, got, tc.want)
		}
	}
}

// A subscription with types of other apps keeps the profiles that work here.
func TestOtherTypesAreSkipped(t *testing.T) {
	got := inspect(strings.Join([]string{
		"ss://c2VjcmV0@vpn.example.com:8388#Other%20app",
		fixtureLink(model.TransportProfileTLSSelfSNIWeb),
		"tuic://secret@vpn.example.com:443",
		"ss://c2VjcmV0@vpn.example.com:8388#Hong Kong 01",
		"vmess://" + strings.Repeat("a", 2*maxLinkBytes),
		"trojan://sec\xffret@vpn.example.com:443#100%",
		"hysteria2://secret@vpn.example.com/?insecure=1#No port",
		"hysteria2://vpn.example.com:443",
	}, "\n"))
	if got.Issue != "" || len(got.Profiles) != 8 {
		t.Fatalf("issue %q, %d rows", got.Issue, len(got.Profiles))
	}
	for i, name := range map[int]string{
		0: "Other app", 2: "tuic", 3: "Hong Kong 01", 4: "vmess", 5: "100%", 6: "No port", 7: "hysteria2",
	} {
		row := got.Profiles[i]
		if row.Issue != "unsupported_profile" || row.Name != name || row.Link != "" || row.ID != "" || row.Host != "" {
			t.Errorf("row %d: %+v", i, row)
		}
	}
	if got.Profiles[1].Issue != "" {
		t.Errorf("the supported profile is lost: %+v", got.Profiles[1])
	}
}

func TestDescribeAndRedactHysteria2(t *testing.T) {
	for _, scheme := range []string{"hysteria2", "hy2"} {
		link := strings.Replace(hysteriaLink("vpn.example.com", 443), "hysteria2", scheme, 1)
		shape := describeLink(link)
		if shape.Issue == "invalid_profile" || shape.Network != "hysteria2" || shape.Security != "tls" || shape.Port != 443 {
			t.Errorf("%s: %+v", scheme, shape)
		}
		for _, r := range []*redactor{newRedactor(link, "203.0.113.7"), newRedactor("", "")} {
			if text := r.text("cannot open " + link + " now"); strings.Contains(text, xhttpTestID) || strings.Contains(text, "vpn.example.com") {
				t.Errorf("%s link is not redacted: %s", scheme, text)
			}
		}
	}
}
