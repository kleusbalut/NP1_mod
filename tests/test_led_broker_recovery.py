import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[1]


class LEDBrokerRecoveryContract(unittest.TestCase):
    def test_broker_restart_preserves_led_notification_state(self):
        unit = (ROOT / "systemd" / "np1-control-broker.service").read_text(encoding="utf-8")
        self.assertIn("RuntimeDirectory=np1-control", unit)
        self.assertIn("RuntimeDirectoryPreserve=restart", unit)

    def test_broker_camera_memory_headroom_exceeds_observed_limit(self):
        unit = (ROOT / "systemd" / "np1-control-broker.service").read_text(encoding="utf-8")
        self.assertIn("MemoryLimit=256M", unit)
        self.assertNotIn("MemoryLimit=128M", unit)

    def test_reproducible_device_update_is_exposed(self):
        run = (ROOT / "tools" / "device" / "run.sh").read_text(encoding="utf-8")
        deploy = (ROOT / "tools" / "deploy.py").read_text(encoding="utf-8")
        script = ROOT / "tools" / "device" / "led-broker-recovery-update.sh"
        self.assertIn("led-broker-recovery-update", run)
        self.assertIn("led-broker-recovery-update", deploy)
        self.assertTrue(script.is_file())
        text = script.read_text(encoding="utf-8")
        self.assertLess(text.index("sha256sum -c SHA256SUMS"), text.index("chmod 0755 bin/ncc"))
        self.assertLess(text.index("chmod 0755 bin/ncc"), text.index("bin/ncc --mode self-test"))
        self.assertIn("RuntimeDirectoryPreserve --value", text)
        self.assertIn("MemoryLimit --value", text)
        self.assertIn("workers-before.txt", text)
        self.assertIn("workers-after.txt", text)


if __name__ == "__main__":
    unittest.main()
