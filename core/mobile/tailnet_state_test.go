package mobile

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestTailnetStateTargetsOnlyTheSelectedIdentity(t *testing.T) {
	home := t.TempDir()
	for _, host := range []string{"phone", "tablet"} {
		if err := writeTestState(home, host); err != nil {
			t.Fatal(err)
		}
	}
	phone, err := tailnetStatePath("https://headscale.example.org", "phone")
	if err != nil {
		t.Fatal(err)
	}
	if found, err := manageTailnetState(home, phone, false); err != nil || !found {
		t.Fatalf("historical state not found: %v, %v", found, err)
	}
	if removed, err := manageTailnetState(home, phone, true); err != nil || !removed {
		t.Fatalf("identity not removed: %v, %v", removed, err)
	}
	if found, err := manageTailnetState(home, phone, false); err != nil || found {
		t.Fatalf("removed identity is still present: %v, %v", found, err)
	}
	tablet, err := tailnetStatePath("https://headscale.example.org", "tablet")
	if err != nil {
		t.Fatal(err)
	}
	if found, err := manageTailnetState(home, tablet, false); err != nil || !found {
		t.Fatalf("second identity was changed: %v, %v", found, err)
	}
	plan := &Plan{stateDir: phone}
	if !tailnetStateOccupied(plan, home, phone) {
		t.Fatal("active identity was not protected")
	}
}

func TestResetRejectsStateDirectorySymlinks(t *testing.T) {
	home, outside := t.TempDir(), t.TempDir()
	stateDir, err := tailnetStatePath("https://headscale.example.org", "phone")
	if err != nil {
		t.Fatal(err)
	}
	if err := writeTestState(outside, "phone"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outside, "tailnet"), filepath.Join(home, "tailnet")); err != nil {
		t.Fatal(err)
	}
	if removed, err := manageTailnetState(home, stateDir, true); err == nil || removed {
		t.Fatalf("accepted a symlinked state directory: %v, %v", removed, err)
	}
	if _, err := os.Stat(filepath.Join(outside, stateDir, tailscaleStateFile)); err != nil {
		t.Fatal(err)
	}
}

func TestEnrollmentValidationReportsEveryInvalidField(t *testing.T) {
	fields, err := ValidateTailnetConfig(`{
		"controlUrl":"https://host:65536",
		"hostname":"../phone",
		"domain":".",
		"authKey":"key with spaces",
		"subnetRoutes":["::/0","::ffff:10.0.0.0/120"]
	}`)
	if err != nil {
		t.Fatal(err)
	}
	var errors map[string]string
	if err := json.Unmarshal([]byte(fields), &errors); err != nil {
		t.Fatal(err)
	}
	if len(errors) != 5 {
		t.Fatalf("expected five field errors, got %s", fields)
	}
}

func TestProxyProfileImportRejectsEmptyDocuments(t *testing.T) {
	for _, input := range []string{"", "null", "- DIRECT", "<html>"} {
		if err := ValidateProxyProfile(input); err == nil {
			t.Errorf("accepted %q", input)
		}
	}
	if err := ValidateProxyProfile("mode: direct\n"); err != nil {
		t.Fatal(err)
	}
}

func writeTestState(home, hostname string) error {
	dir := filepath.Join(home, tailnetStateDir("https://headscale.example.org", hostname))
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(dir, tailscaleStateFile), []byte("{}"), 0600)
}
