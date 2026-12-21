#!/usr/bin/env python3
"""The installer's two halves: verify the pin, and never leave it unconfigured."""

from __future__ import annotations

import hashlib
import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SPEC = importlib.util.spec_from_file_location(
    "install_diffoscope", Path(__file__).with_name("install_diffoscope.py")
)
installer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(installer)


class VerifyTest(unittest.TestCase):
    def test_a_pinned_archive_is_accepted(self) -> None:
        package, digest = next(iter(installer.PACKAGES.items()))
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / f"{package}_259_all.deb"
            archive.write_bytes(b"pinned bytes")
            installer.verify(archive, hashlib.sha256(b"pinned bytes").hexdigest())

    def test_a_tampered_archive_is_refused(self) -> None:
        package, digest = next(iter(installer.PACKAGES.items()))
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / f"{package}_259_all.deb"
            archive.write_bytes(b"tampered bytes")
            with self.assertRaises(SystemExit) as raised:
                installer.verify(archive, digest)
            self.assertIn("!=", str(raised.exception))

    def test_install_configures_dependencies_even_when_dpkg_fails(self) -> None:
        """dpkg -i leaves the package unconfigured when a dependency is missing; apt finishes it."""
        calls: list[list[str]] = []

        def fake_run(command, **kwargs):
            calls.append(command)
            if command[1] == "dpkg":
                return mock.Mock(returncode=1)
            return mock.Mock(returncode=0)

        with mock.patch.object(installer.subprocess, "run", side_effect=fake_run):
            installer.install([Path("/tmp/diffoscope_259_all.deb")])

        self.assertEqual(calls[0][:3], ["sudo", "dpkg", "-i"])
        self.assertEqual(
            calls[1], ["sudo", "apt-get", "-f", "install", "-y", "--no-install-recommends", "--no-upgrade"]
        )


if __name__ == "__main__":
    unittest.main()
