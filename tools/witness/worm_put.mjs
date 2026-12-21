#!/usr/bin/env node
/**
 * Append-only PUT to the parent-owned WORM bucket (S3 or Cloudflare R2), zero dependencies.
 *
 * The server holds a write token whose policy allows only `s3:PutObject` under two prefixes
 * (`checkpoints/` and `backups/`). That is the security boundary; this module is the client
 * that never needs anything more than PUT. There is deliberately no DeleteObject, no
 * PutObjectRetention, and no bucket-policy call anywhere in this file, because a token that
 * could re-word an Object Lock header is a token that could shorten the retention it is
 * supposed to have.
 *
 * SigV4 is signed by hand with `node:crypto` and is pinned against the botocore-produced
 * fixtures in `tools/witness/fixtures/sigv4-vectors.json`, the same vectors the Python
 * monitor is checked against.
 *
 * Local mirror: `PD_WORM_LOCAL_DIR` (or `--dir`) writes the object under that directory
 * instead of a network PUT. It exists for tests and for a parent's own mirror; it is NOT
 * Object Lock, and the monitor refuses to call a local directory WORM.
 *
 * CLI:
 *   node tools/witness/worm_put.mjs --key <key> --file <path> [--dir <path>]
 *   node tools/witness/worm_put.mjs --key <key> --stdin [--dir <path>]
 * Environment for S3/R2:
 *   PD_WORM_ENDPOINT, PD_WORM_BUCKET, PD_WORM_REGION, PD_WORM_ACCESS_KEY, PD_WORM_SECRET_KEY
 */

import { createHash, createHmac } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

function uriEncode(value) {
  return encodeURIComponent(value).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);
}

function canonicalQuery(query) {
  if (!query) return '';
  const pairs = [];
  for (const part of query.split('&')) {
    if (part === '') continue;
    const [rawKey, ...rest] = part.split('=');
    const key = uriEncode(decodeURIComponent(rawKey.replace(/\+/g, ' ')));
    const value = uriEncode(decodeURIComponent(rest.join('=').replace(/\+/g, ' ')));
    pairs.push([key, value]);
  }
  pairs.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0));
  return pairs.map(([key, value]) => `${key}=${value}`).join('&');
}

export function sha256Hex(data) {
  return createHash('sha256').update(data).digest('hex');
}

function hmac(key, message) {
  return createHmac('sha256', key).update(message).digest();
}

/**
 * The headers that authenticate one request. Pure function of its arguments.
 * `timestamp` is `YYYYMMDDTHHMMSSZ` or a Date; the S3 timestamp is always UTC.
 */
export function sigv4Headers({
  method,
  url,
  region,
  accessKey,
  secretKey,
  timestamp,
  payloadSha256,
  sessionToken,
  service = 's3',
}) {
  const parsed = new URL(url);
  const stamp =
    timestamp instanceof Date
      ? `${timestamp.toISOString().replace(/[-:]/g, '').replace(/\.\d{3}Z$/, 'Z')}`
      : String(timestamp);
  const amzDate = stamp;
  const datestamp = amzDate.slice(0, 8);
  const pathSegments = parsed.pathname.split('/').map((segment) => uriEncode(decodeURIComponent(segment)));
  let canonicalUri = pathSegments.join('/') || '/';
  if (!canonicalUri.startsWith('/')) canonicalUri = `/${canonicalUri}`;

  const headers = {
    host: parsed.host,
    'x-amz-content-sha256': payloadSha256,
    'x-amz-date': amzDate,
  };
  if (sessionToken) headers['x-amz-security-token'] = sessionToken;
  const names = Object.keys(headers).sort();
  const signedHeaders = names.join(';');
  const canonicalHeaders = names.map((name) => `${name}:${String(headers[name]).trim()}\n`).join('');
  const canonicalRequest = [
    method.toUpperCase(),
    canonicalUri,
    canonicalQuery(parsed.search.replace(/^\?/, '')),
    canonicalHeaders,
    signedHeaders,
    payloadSha256,
  ].join('\n');

  const scope = `${datestamp}/${region}/${service}/aws4_request`;
  const stringToSign = ['AWS4-HMAC-SHA256', amzDate, scope, sha256Hex(canonicalRequest)].join('\n');
  const kDate = hmac(`AWS4${secretKey}`, datestamp);
  const kRegion = hmac(kDate, region);
  const kService = hmac(kRegion, service);
  const kSigning = hmac(kService, 'aws4_request');
  const signature = createHmac('sha256', kSigning).update(stringToSign).digest('hex');

  const out = {
    Host: parsed.host,
    'x-amz-date': amzDate,
    'x-amz-content-sha256': payloadSha256,
    Authorization: `AWS4-HMAC-SHA256 Credential=${accessKey}/${scope}, SignedHeaders=${signedHeaders}, Signature=${signature}`,
  };
  if (sessionToken) out['x-amz-security-token'] = sessionToken;
  return out;
}

/** The object URL for one key on the configured S3/R2 bucket (path-style, as R2 expects). */
export function objectUrl(endpoint, bucket, key) {
  const base = endpoint.replace(/\/$/, '');
  const encodedKey = key.split('/').map(uriEncode).join('/');
  return `${base}/${uriEncode(bucket)}/${encodedKey}`;
}

function writeLocal(directory, key, body) {
  // A path traversal in a key would escape the parent's mirror; the key shape is checked by
  // the caller, and this is the second refusal.
  if (key.includes('..') || key.startsWith('/')) throw new Error(`refusing unsafe WORM key ${key}`);
  const target = join(resolve(directory), key);
  mkdirSync(dirname(target), { recursive: true });
  // A WORM object is never rewritten: an existing key is an error, not an overwrite.
  writeFileSync(target, body, { flag: 'wx' });
  return { local: true, path: target, key };
}

/**
 * Put one object. Returns `{ key, sha256, status, local? }`.
 *
 * `noOverwrite`: local mirrors refuse an existing key. On S3/R2 Object Lock plus a versioned
 * bucket makes the storage refuse a rewrite; the client STILL never sends a DELETE or a
 * retention change, so the only hammer it has is an append.
 *
 * `allowedPrefixes`: when given, the key must sit under one of them. The bucket policy is the
 * real boundary, but a client that can be pointed anywhere with `--key` is a foot-gun: one
 * typo in a cron line writes outside the family's own prefix, where the monitor's scope check
 * cannot see it and the token's policy (if it is correctly scoped) is the only thing left.
 */
export async function putObject({
  key,
  body,
  endpoint = process.env.PD_WORM_ENDPOINT,
  bucket = process.env.PD_WORM_BUCKET,
  region = process.env.PD_WORM_REGION ?? 'auto',
  accessKey = process.env.PD_WORM_ACCESS_KEY,
  secretKey = process.env.PD_WORM_SECRET_KEY,
  localDir = process.env.PD_WORM_LOCAL_DIR,
  fetchImpl = globalThis.fetch,
  contentType = 'application/json',
  now = new Date(),
  allowedPrefixes = null,
}) {
  const bytes = Buffer.isBuffer(body) ? body : Buffer.from(body);
  const digest = sha256Hex(bytes);
  if (allowedPrefixes && !allowedPrefixes.some((prefix) => key.startsWith(prefix))) {
    throw new Error(`refusing WORM key outside ${allowedPrefixes.join(', ')}: ${key}`);
  }
  if (localDir) {
    const result = writeLocal(localDir, key, bytes);
    return { ...result, sha256: digest, status: 'local' };
  }
  if (!endpoint || !bucket) throw new Error('PD_WORM_ENDPOINT and PD_WORM_BUCKET are required');
  if (!accessKey || !secretKey) throw new Error('PD_WORM_ACCESS_KEY and PD_WORM_SECRET_KEY are required');
  const url = objectUrl(endpoint, bucket, key);
  const signed = sigv4Headers({
    method: 'PUT',
    url,
    region,
    accessKey,
    secretKey,
    timestamp: now,
    payloadSha256: digest,
  });
  // lgtm[js/file-access-to-http] -- this tool's sole purpose is an operator-selected,
  // append-only upload to the configured WORM endpoint; the key and endpoint are validated
  // configuration, not a browser-controlled destination.
  const response = await fetchImpl(url, {
    method: 'PUT',
    // Conditional append: Object Lock keeps versions, but an If-None-Match: * makes the
    // storage refuse a second write to an existing key rather than silently replacing the
    // object a parent may already have checked. Ordinary (not x-amz-*) so SigV4 does not need
    // to sign it.
    headers: { ...signed, 'content-type': contentType, 'if-none-match': '*' },
    body: bytes,
  });
  if (!response.ok) {
    const text = await response.text().catch(() => '');
    throw new Error(`WORM PUT ${key} failed: HTTP ${response.status} ${text.slice(0, 200)}`);
  }
  return { key, sha256: digest, status: response.status, url };
}

function parseArgs(argv) {
  const args = {};
  for (let index = 0; index < argv.length; index += 1) {
    const item = argv[index];
    if (item === '--key') args.key = argv[++index];
    else if (item === '--file') args.file = argv[++index];
    else if (item === '--dir') args.dir = argv[++index];
    else if (item === '--content-type') args.contentType = argv[++index];
    else if (item === '--stdin') args.stdin = true;
    else throw new Error(`unknown argument ${item}`);
  }
  if (!args.key) throw new Error('--key is required');
  if (!args.file && !args.stdin) throw new Error('--file or --stdin is required');
  return args;
}

async function main(argv) {
  const args = parseArgs(argv);
  const body = args.stdin ? readFileSync(0) : readFileSync(args.file);
  const family = process.env.PD_WORM_FAMILY_HASH ?? '';
  const allowedPrefixes = family
    ? [`checkpoints/${family}/`, `backups/${family}/`]
    : null;
  const result = await putObject({
    key: args.key,
    body,
    localDir: args.dir ?? process.env.PD_WORM_LOCAL_DIR,
    contentType: args.contentType ?? 'application/json',
    allowedPrefixes,
  });
  process.stdout.write(`${JSON.stringify(result)}\n`);
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main(process.argv.slice(2)).catch((error) => {
    process.stderr.write(`${error.message}\n`);
    process.exit(1);
  });
}
