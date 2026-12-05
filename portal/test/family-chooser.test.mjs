import assert from "node:assert/strict";
import test from "node:test";
import { familyChooserPage } from "../src/lib/family-chooser.js";

test("family chooser escapes family labels and URL-encodes identifiers", () => {
  const html = familyChooserPage([
    {
      id: 'family/1" onclick="alert(1)',
      name: '<img src=x onerror="alert(1)"> & household',
    },
  ]);

  assert.match(html, /&lt;img src=x onerror=&quot;alert\(1\)&quot;&gt; &amp; household/);
  assert.doesNotMatch(html, /<img\b[^>]*>/);
  assert.match(html, /&lt;img src=x onerror=&quot;alert\(1\)&quot;&gt;/);
  assert.match(html, /href="\/f\/family%2F1%22%20onclick%3D%22alert\(1\)"/);
});
