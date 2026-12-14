#!/usr/bin/env python3
"""What `deploy/systemd/pd-stack-firewall.service` has to say, and why (R12-SC-07).

The unit's job is to keep the local Supabase stack off the network. It is a list of
iptables invocations, so the ways it can silently stop working are structural: a rule in
the wrong chain (a published container port is forwarded traffic, which INPUT never sees),
a missing address family, rules that stack on every restart, or a DOCKER-USER line that
fails the whole unit on a host where docker has not created the chain yet.

Each rule below is broken in a copy of the unit and the rule is asserted to notice.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

UNIT = Path(__file__).resolve().parent / "systemd" / "pd-stack-firewall.service"
STACK_PORT = "54321:54329"


def exec_lines(text: str) -> list[str]:
    return [line for line in text.splitlines() if line.startswith("ExecStart=")]


def ordering(text: str) -> list[str]:
    problems = []
    after = [line for line in text.splitlines() if line.startswith(("After=", "Wants="))]
    if not any("docker.service" in line for line in after if line.startswith("After=")):
        problems.append("the unit is not ordered after docker.service, whose chains it edits")
    return problems


def both_families_in_input(text: str) -> list[str]:
    problems = []
    for binary, port in (
        ("iptables", "54321"),
        ("iptables", "54322:54329"),
        ("iptables-legacy", "54321"),
        ("iptables-legacy", "54322:54329"),
        ("ip6tables", STACK_PORT),
    ):
        wanted = f"/usr/sbin/{binary} -C INPUT"
        if not any(wanted in line and f"--dport {port}" in line or
                   (wanted in line and f"--dports {port}" in line) for line in exec_lines(text)):
            problems.append(f"no INPUT drop for {binary} on {port}")
    return problems


def docker_user_chain(text: str) -> list[str]:
    problems = []
    lines = [line for line in exec_lines(text) if "DOCKER-USER" in line]
    for binary in ("iptables", "iptables-legacy", "ip6tables"):
        matching = [line for line in lines if f"/usr/sbin/{binary} " in line]
        if not matching:
            problems.append(f"no DOCKER-USER rule for {binary}: published ports are forwarded traffic")
            continue
        line = matching[0]
        if f"-I DOCKER-USER" not in line or "! -i lo" not in line or "-j DROP" not in line:
            problems.append(f"{binary} DOCKER-USER rule must insert ahead of docker's and drop non-loopback")
        if f"/usr/sbin/{binary} -S DOCKER-USER" not in line:
            problems.append(f"{binary} DOCKER-USER rule assumes the chain exists")
    return problems


def rules_are_idempotent(text: str) -> list[str]:
    problems = []
    for line in exec_lines(text):
        if "-A " in line:
            problems.append("a rule is appended unconditionally: restarts stack it up")
        if "-I " in line and "-C " not in line:
            problems.append("a rule is inserted without first checking for an identical one")
    return problems


RULES = (
    ("ordering", ordering),
    ("input", both_families_in_input),
    ("docker-user", docker_user_chain),
    ("idempotent", rules_are_idempotent),
)


class StackFirewallTest(unittest.TestCase):
    def setUp(self) -> None:
        self.text = UNIT.read_text(encoding="utf-8")

    def test_the_real_unit_keeps_every_rule(self) -> None:
        for name, rule in RULES:
            with self.subTest(rule=name):
                self.assertEqual([], rule(self.text))

    def test_a_missing_ordering_is_noticed(self) -> None:
        broken = self.text.replace("After=local-fs.target docker.service", "After=local-fs.target")
        self.assertTrue(ordering(broken))

    def test_a_missing_address_family_is_noticed(self) -> None:
        broken = "\n".join(
            line for line in self.text.splitlines()
            if not (line.startswith("ExecStart=") and "-S DOCKER-USER" in line and "ip6tables" in line)
        )
        self.assertTrue(docker_user_chain(broken))

    def test_a_docker_user_rule_without_the_chain_check_is_noticed(self) -> None:
        broken = self.text.replace(
            "if /usr/sbin/ip6tables -S DOCKER-USER >/dev/null 2>&1; then ", "", 1
        ).replace(
            " -j DROP; fi", " -j DROP", 1
        )
        self.assertTrue(docker_user_chain(broken))

    def test_an_unconditional_append_is_noticed(self) -> None:
        broken = self.text.replace(
            "/usr/sbin/iptables -C INPUT -i lo -j ACCEPT || /usr/sbin/iptables -I INPUT 1 -i lo -j ACCEPT",
            "/usr/sbin/iptables -A INPUT -i lo -j ACCEPT",
        )
        self.assertTrue(rules_are_idempotent(broken))

    def test_a_missing_input_rule_is_noticed(self) -> None:
        broken = re.sub(r"^ExecStart=.*iptables-legacy -C INPUT -p tcp --dport 54321.*$",
                        "", self.text, flags=re.MULTILINE)
        self.assertTrue(both_families_in_input(broken))


if __name__ == "__main__":
    unittest.main()
