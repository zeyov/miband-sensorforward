"""Unit tests for automatic Windows Firewall rule handling (no real UAC prompt)."""
from __future__ import annotations

import sys
import unittest
from pathlib import Path
from unittest import mock

HOST_ROOT = Path(__file__).resolve().parent.parent
if str(HOST_ROOT) not in sys.path:
    sys.path.insert(0, str(HOST_ROOT))

from sensor_host import firewall  # noqa: E402


class FirewallTests(unittest.TestCase):
    def test_rule_names(self):
        self.assertEqual(
            firewall.rule_names(9000),
            ["Sensor Forward Host TCP 9000", "Sensor Forward Host UDP 9000"],
        )

    def test_rules_present_requires_both_tcp_and_udp_on_private_or_domain(self):
        good = (
            "Sensor Forward Host TCP 9000|True|Inbound|Allow|Private, Domain\n"
            "Sensor Forward Host UDP 9000|True|Inbound|Allow|Private, Domain\n"
        )
        with mock.patch.object(firewall, "is_windows", return_value=True), \
             mock.patch.object(firewall, "_run_ps", return_value=(0, good, "")):
            self.assertTrue(firewall.rules_present(9000))

        only_public = (
            "Sensor Forward Host TCP 9000|True|Inbound|Allow|Public\n"
            "Sensor Forward Host UDP 9000|True|Inbound|Allow|Public\n"
        )
        with mock.patch.object(firewall, "is_windows", return_value=True), \
             mock.patch.object(firewall, "_run_ps", return_value=(0, only_public, "")):
            self.assertFalse(firewall.rules_present(9000))

        only_tcp = "Sensor Forward Host TCP 9000|True|Inbound|Allow|Private\n"
        with mock.patch.object(firewall, "is_windows", return_value=True), \
             mock.patch.object(firewall, "_run_ps", return_value=(0, only_tcp, "")):
            self.assertFalse(firewall.rules_present(9000))

    def test_ensure_rules_skips_elevation_when_present(self):
        with mock.patch.object(firewall, "is_windows", return_value=True), \
             mock.patch.object(firewall, "rules_present", return_value=True), \
             mock.patch.object(firewall, "add_rules_elevated") as add:
            self.assertTrue(firewall.ensure_rules(9000))
            add.assert_not_called()

    def test_ensure_rules_elevates_when_missing(self):
        with mock.patch.object(firewall, "is_windows", return_value=True), \
             mock.patch.object(firewall, "rules_present", return_value=False), \
             mock.patch.object(firewall, "add_rules_elevated", return_value=True) as add:
            self.assertTrue(firewall.ensure_rules(9000))
            add.assert_called_once_with(9000)


if __name__ == "__main__":
    unittest.main()
