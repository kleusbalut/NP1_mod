//go:build !linux

package adapters

import "os/exec"

func confineMJPEG(cmd *exec.Cmd)       {}
func lowerMJPEGPriority(cmd *exec.Cmd) {}
func killMJPEG(cmd *exec.Cmd) {
	if cmd.Process != nil {
		_ = cmd.Process.Kill()
	}
}
