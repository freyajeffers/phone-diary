#!/usr/bin/env python3
"""Install the pinned diffoscope, or refuse to install anything (R12-SC-01).

`apt-get install diffoscope` installs whatever the runner image's index resolves that
day. That is how the tool that explains a reproducibility difference became a different
program between runs: ubuntu-24.04 served diffoscope 249, then 259. A pin in a comment
does not stop that, so this script:

* reads the exact package names and SHA-256 digests from ``DIFFOSCOPE_PACKAGES`` in
  ``tools/reproducible_build.py`` (one statement of the pin, used by the installer and by
  the ``--diffoscope require`` check);
* downloads each package at that exact version with ``apt-get download``;
* hashes it and exits non-zero on any mismatch, installing nothing;
* installs the verified archives with ``dpkg -i`` and prints the version that resulted.

The archives are pinned but their dependencies are not: ``diffoscope-minimal`` needs
python3 packages the runner image may lack (ubuntu-24.04's image had no
python3-libarchive-c), and ``dpkg -i`` alone leaves the package unconfigured. After the
pinned archives are installed this script asks apt to configure them, resolving only
those dependencies from the distribution (``apt-get -f install`` with
``--no-upgrade``: it can add a missing dependency but never replaces the pinned
diffoscope itself).

Usage:

    python3 tools/install_diffoscope.py              # download, verify, install
    python3 tools/install_diffoscope.py --print      # print the pin and the URLs
    python3 tools/install_diffoscope.py --archives DIR  # verify archives already in DIR

Exit codes: 0 installed (or verified), 1 a package did not match the pin, 2 usage.
"""

from __future__ import annotations

import argparse
import hashlib
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import reproducible_build as gate  # noqa: E402

VERSION = gate.DIFFOSCOPE_VERSION
PACKAGES = gate.DIFFOSCOPE_PACKAGES


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify(archive: Path, expected: str) -> None:
    actual = sha256(archive)
    if actual != expected:
        raise SystemExit(f"{archive.name}: sha256 {actual} != pinned {expected}")


def download(directory: Path) -> list[Path]:
    archives: list[Path] = []
    for package, expected in PACKAGES.items():
        subprocess.run(
            ["apt-get", "download", f"{package}={VERSION}"],
            cwd=directory,
            check=True,
        )
        (archive,) = sorted(directory.glob(f"{package}_*.deb"))
        verify(archive, expected)
        archives.append(archive)
    return archives


def install(archives: list[Path]) -> None:
    """Install the verified archives, then let apt configure their dependencies.

    ``dpkg -i`` refuses to configure a package whose dependencies are missing, and the
    pinned archives cannot carry them: the runner image is what lacks (say)
    python3-libarchive-c. ``apt-get -f install`` installs exactly the missing
    dependencies and configures the pending packages; ``--no-upgrade`` keeps it from
    replacing the pinned diffoscope with the distribution's own version.
    """
    subprocess.run(["sudo", "dpkg", "-i", *(str(a) for a in archives)], check=False)
    subprocess.run(
        ["sudo", "apt-get", "-f", "install", "-y", "--no-install-recommends", "--no-upgrade"],
        check=True,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--print", action="store_true", help="print the pin and exit")
    parser.add_argument("--archives", help="verify (and install) archives already downloaded here")
    parser.add_argument("--no-install", action="store_true", help="verify only")
    args = parser.parse_args(argv)

    if args.print:
        print(f"diffoscope {VERSION}")
        for package, digest in PACKAGES.items():
            print(f"  {package} sha256={digest}")
        return 0

    if args.archives:
        directory = Path(args.archives)
        archives = []
        for package, expected in PACKAGES.items():
            (archive,) = sorted(directory.glob(f"{package}_*.deb"))
            verify(archive, expected)
            archives.append(archive)
        if not args.no_install:
            install(archives)
    else:
        with tempfile.TemporaryDirectory(prefix="pd-diffoscope-") as directory:
            archives = download(Path(directory))
            if not args.no_install:
                install(archives)
    if args.no_install:
        print(f"diffoscope {VERSION}: all packages match the pin")
    else:
        version = subprocess.run(
            ["diffoscope", "--version"], check=True, capture_output=True, text=True
        ).stdout.strip()
        print(f"diffoscope: {version} (pinned {VERSION})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
