// Prototype of the host-side attestation check described in §19.3 / §19.8.
// Scope: chain validity + attestation-extension presence + minimal KeyDescription parse.
// Not in scope: the Android-specific ASN.1 fields (verified in Phase 0 against a device chain).
import { readFileSync } from 'node:fs';
import { X509Certificate } from 'node:crypto';

const ATTESTATION_OID = '1.3.6.1.4.1.11129.2.1.17';

function encodeOID(dotted) {
  const parts = dotted.split('.').map(Number);
  const out = [parts[0] * 40 + parts[1]];
  for (const p of parts.slice(2)) {
    const stack = [p & 0x7f];
    let v = p >>> 7;
    while (v > 0) { stack.unshift((v & 0x7f) | 0x80); v >>>= 7; }
    out.push(...stack);
  }
  return Buffer.from([0x06, out.length, ...out]);
}

const OID_DER = encodeOID(ATTESTATION_OID);

function readTLV(buf, offset) {
  const tag = buf[offset];
  let len = buf[offset + 1];
  let header = 2;
  if (len & 0x80) {
    const n = len & 0x7f;
    len = 0;
    for (let i = 0; i < n; i++) len = (len << 8) | buf[offset + 2 + i];
    header = 2 + n;
  }
  return { tag, len, start: offset + header, end: offset + header + len, headerLen: header };
}

function extractAttestationExtension(rawDer) {
  const at = rawDer.indexOf(OID_DER);
  if (at === -1) return { present: false };

  // After the OID comes the extension value as an OCTET STRING.
  const maybeOctet = readTLV(rawDer, at + OID_DER.length);
  if (maybeOctet.tag !== 0x04) return { present: true, parsable: false, reason: 'extension value is not an OCTET STRING' };

  const keyDescription = rawDer.subarray(maybeOctet.start, maybeOctet.end);
  const seq = readTLV(keyDescription, 0);
  if (seq.tag !== 0x30) return { present: true, parsable: false, reason: 'KeyDescription is not a SEQUENCE' };

  const version = readTLV(keyDescription, seq.start);
  let attestationVersion = null;
  if (version.tag === 0x02) {
    let v = 0;
    for (let i = version.start; i < version.end; i++) v = (v << 8) | keyDescription[i];
    attestationVersion = v;
  }
  return { present: true, parsable: true, attestationVersion, bytes: maybeOctet.len };
}

function verify({ leafPem, rootPem, label }) {
  const leaf = new X509Certificate(leafPem);
  const root = new X509Certificate(rootPem);
  const now = Date.now();

  const issuedByRoot = leaf.checkIssued(root);
  let signatureValid = false;
  try { signatureValid = leaf.verify(root.publicKey); } catch { signatureValid = false; }

  const withinValidity = now >= Date.parse(leaf.validFrom) && now <= Date.parse(leaf.validTo);
  const ext = extractAttestationExtension(leaf.raw);

  return {
    label,
    subject: leaf.subject.replace(/\n/g, ' '),
    issued_by_root: issuedByRoot,
    signature_valid: signatureValid,
    within_validity: withinValidity,
    attestation_extension: ext,
    accepted: issuedByRoot && signatureValid && withinValidity && ext.present,
  };
}

const leafPem = readFileSync('leaf.pem', 'utf8');
const cases = [
  { leafPem, rootPem: readFileSync('root.pem', 'utf8'), label: 'trusted root' },
  { leafPem, rootPem: readFileSync('rogue.pem', 'utf8'), label: 'untrusted/rogue root' },
];

for (const c of cases) console.log(JSON.stringify(verify(c), null, 2));
