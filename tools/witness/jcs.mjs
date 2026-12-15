/**
 * RFC 8785 (JCS) canonical JSON for the host-side witnessing tools.
 *
 * The Python canonicaliser (`canonical.py`) and the browser verifier
 * (`tools/verify/verify_core.js`) already share this rule set; the anchoring daemon needs
 * the same bytes for the checkpoint digest it sends to Rekor/TSA and writes to the WORM
 * bucket, so it uses the same algorithm here rather than inventing a second one.
 *
 * Node's own `JSON.stringify` already spells numbers the ECMAScript way RFC 8785 pins.
 * What has to be added is deterministic key order (UTF-16 code units, which is what `<`
 * compares on JavaScript strings) and a refusal of values JSON cannot represent.
 */

export class JCSError extends Error {}

function jcsString(value) {
  let out = '"';
  for (let index = 0; index < value.length; index += 1) {
    const code = value.charCodeAt(index);
    const character = value[index];
    if (character === '"') out += '\\"';
    else if (character === '\\') out += '\\\\';
    else if (character === '\b') out += '\\b';
    else if (character === '\f') out += '\\f';
    else if (character === '\n') out += '\\n';
    else if (character === '\r') out += '\\r';
    else if (character === '\t') out += '\\t';
    else if (code < 0x20) out += `\\u${code.toString(16).padStart(4, '0')}`;
    else if (code >= 0xd800 && code <= 0xdbff) {
      const next = value.charCodeAt(index + 1);
      if (!(next >= 0xdc00 && next <= 0xdfff)) {
        throw new JCSError('lone surrogate in string');
      }
      out += character + value[index + 1];
      index += 1;
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      throw new JCSError('lone surrogate in string');
    } else out += character;
  }
  return `${out}"`;
}

function jcsNumber(value) {
  if (!Number.isFinite(value)) throw new JCSError('NaN and infinities have no JSON spelling');
  if (Object.is(value, -0)) return '0';
  // `String(Number)` is ECMAScript's Number::toString, which RFC 8785 pins. Integers past
  // 2^53 have already lost precision by the time JSON.parse hands them over; the Python
  // half refuses an authored integer that large, and this half formats what it has.
  return String(value);
}

export function canonicalJson(value) {
  if (value === null || value === undefined) return 'null';
  const type = typeof value;
  if (type === 'boolean') return value ? 'true' : 'false';
  if (type === 'string') return jcsString(value);
  if (type === 'number') return jcsNumber(value);
  if (Array.isArray(value)) {
    return `[${value.map(canonicalJson).join(',')}]`;
  }
  if (type === 'object') {
    const keys = Object.keys(value)
      .filter((key) => value[key] !== undefined)
      .sort((left, right) => (left < right ? -1 : left > right ? 1 : 0));
    return `{${keys.map((key) => `${jcsString(key)}:${canonicalJson(value[key])}`).join(',')}}`;
  }
  throw new JCSError(`${type} has no canonical JSON spelling`);
}

export function canonicalBytes(value) {
  return Buffer.from(canonicalJson(value), 'utf8');
}
