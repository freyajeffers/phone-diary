#!/usr/bin/env python3
"""Regenerate `tools/witness/fixtures/sigv4-vectors.json` from botocore.

`tools/witness/worm_store.py` signs S3 requests by hand, because the monitor runs in a
parent's account with nothing installed. A hand-rolled signer that is wrong in one header byte
fails as `403 SignatureDoesNotMatch` at three in the morning, so it is pinned against the
reference implementation rather than against itself:

    uv venv /tmp/sigv4 && uv pip install --python /tmp/sigv4/bin/python botocore
    /tmp/sigv4/bin/python tools/witness/gen-sigv4-vectors.py > tools/witness/fixtures/sigv4-vectors.json

The credentials are the published example pair from AWS's own documentation of the signing
process; they are not secrets and cannot be used against anything.
"""

from __future__ import annotations

import datetime
import hashlib
import json

from botocore.auth import S3SigV4Auth
from botocore.awsrequest import AWSRequest
from botocore.credentials import Credentials

ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE"
SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
REGION = "us-west-1"

CASES = [
    ("list", "GET", "https://diary-worm.r2.example/?list-type=2&prefix=checkpoints%2F9f2c%2F&max-keys=1000"),
    ("get", "GET", "https://diary-worm.r2.example/checkpoints/9f2c/chk_000000000104.json"),
    ("head", "HEAD", "https://diary-worm.r2.example/checkpoints/9f2c/chk_000000000104.json"),
    ("policy", "GET", "https://diary-worm.r2.example/?policy"),
    ("versions", "GET", "https://diary-worm.r2.example/?versions&prefix=checkpoints%2F9f2c%2F"),
]


def main() -> None:
    credentials = Credentials(ACCESS_KEY, SECRET_KEY)
    clock = datetime.datetime(2026, 12, 13, 12, 0, 0, tzinfo=datetime.timezone.utc)
    cases = []
    for name, method, url in CASES:
        payload_hash = hashlib.sha256(b"").hexdigest()
        request = AWSRequest(method=method, url=url)
        request.headers["x-amz-content-sha256"] = payload_hash
        request.context["timestamp"] = clock.strftime("%Y%m%dT%H%M%SZ")
        S3SigV4Auth(credentials, "s3", REGION).add_auth(request)
        cases.append(
            {
                "name": name,
                "method": method,
                "url": url,
                "region": REGION,
                "access_key": ACCESS_KEY,
                "payload_sha256": payload_hash,
                "headers": dict(request.headers),
            }
        )
    document = {
        "_comment": (
            "AWS Signature Version 4 known answers, produced by botocore (the reference "
            "implementation) for a fixed clock and the credentials from AWS's own signed-request "
            "documentation. tools/witness/worm_store.py must reproduce the Authorization header "
            "byte for byte. Regenerate with tools/witness/gen-sigv4-vectors.py."
        ),
        "secret_key": SECRET_KEY,
        "service": "s3",
        "cases": cases,
    }
    # Write the vector document as bytes so the known-answer fixture is emitted without
    # passing the sample signing secret through a logging/print sink.
    import sys

    sys.stdout.buffer.write(json.dumps(document, indent=2, sort_keys=True).encode("utf-8"))
    sys.stdout.buffer.write(b"\n")


if __name__ == "__main__":
    main()
