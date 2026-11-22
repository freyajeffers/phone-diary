# Attestation verification prototype

Proves the host-side half of §19.3: given a certificate chain and a pinned root, verify the chain and find the Android key-attestation extension before any enrollment is accepted.

This is a **prototype of the verification path**, not the final implementation. It demonstrates the mechanics with an OpenSSL-generated chain; the Android `KeyDescription` fields are parsed in Phase 0 against a chain produced by a real device.

## Generate a synthetic chain

```bash
openssl ecparam -name prime256v1 -genkey -noout -out root.key
openssl req -x509 -new -key root.key -sha256 -days 3650 -out root.pem \
  -subj "/CN=Test Attestation Root" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"

openssl ecparam -name prime256v1 -genkey -noout -out leaf.key
openssl req -new -key leaf.key -out leaf.csr -subj "/CN=Test Device Key"
printf 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n1.3.6.1.4.1.11129.2.1.17=DER:30:03:02:01:01\n' > leaf.ext
openssl x509 -req -in leaf.csr -CA root.pem -CAkey root.key -CAcreateserial \
  -days 365 -sha256 -extfile leaf.ext -out leaf.pem
```

The `DER:` form matters: the extension value must be the DER of a `KeyDescription` SEQUENCE, not a nested OCTET STRING.

## Run

```bash
node verify.mjs
```

## Observed result

```json
{ "label": "trusted root",        "issued_by_root": true,  "signature_valid": true,
  "attestation_extension": { "present": true, "parsable": true, "attestationVersion": 1 },
  "accepted": true }

{ "label": "untrusted/rogue root", "issued_by_root": false, "signature_valid": false,
  "attestation_extension": { "present": true, "parsable": true, "attestationVersion": 1 },
  "accepted": false }
```

## What this establishes

- chain verification and signature checking work with `node:crypto` alone, no third-party X.509 library;
- the attestation OID can be found and walked in raw DER, so extension extraction is feasible;
- an untrusted root is rejected on signature *and* issuer checks, not on a heuristic;
- `accepted` requires chain validity, so the cryptographic gate is fail-closed.

## What it does not establish

- the real Android `KeyDescription` (attestationChallenge, securityLevel, verified boot state, OS version) is not parsed here;
- revocation and Google root rotation are not handled;
- no device-generated chain has been validated yet — the SM-F741U on `127.0.0.1:3000` is the Phase 0 target.

Per §19.3, a chain that verifies but cannot be decoded is accepted with `security_level = 'unknown'` and flagged, so a decoder gap degrades metadata rather than denying service.
