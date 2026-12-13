package mobile

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
)

const tailscaleStateFile = "tailscaled.state"

func tailnetStatePath(controlURL, hostname string) (string, error) {
	fields, control := validateIdentity(controlURL, hostname)
	if len(fields) != 0 {
		return "", errors.New("invalid Tailnet identity")
	}
	return tailnetStateDir(control.String(), hostname), nil
}

func manageTailnetState(home, stateDir string, remove bool) (bool, error) {
	root, err := os.OpenRoot(home)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer root.Close()

	for _, directory := range []string{"tailnet", stateDir} {
		info, err := root.Lstat(directory)
		if errors.Is(err, fs.ErrNotExist) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		if !info.IsDir() {
			return false, errors.New("invalid Tailnet state directory")
		}
	}
	if remove {
		return true, root.RemoveAll(stateDir)
	}
	info, err := root.Lstat(filepath.Join(stateDir, tailscaleStateFile))
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return info.Mode().IsRegular(), nil
}

func tailnetStateOccupied(plan *Plan, home, stateDir string) bool {
	if plan.stateDir == stateDir {
		return true
	}
	if plan.raw == nil {
		return false
	}
	for _, proxy := range plan.raw.Proxy {
		if proxy["type"] != "tailscale" {
			continue
		}
		dir, _ := proxy["state-dir"].(string)
		if !filepath.IsAbs(dir) {
			dir = filepath.Join(home, dir)
		}
		if filepath.Clean(dir) == filepath.Join(home, stateDir) {
			return true
		}
	}
	return false
}
