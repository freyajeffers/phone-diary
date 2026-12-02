import assert from "node:assert/strict";
import test from "node:test";

import { classifyCanonicalError } from "./contract.js";

test("JWT failures become a stable 401 without leaking provider details", () => {
  const result = classifyCanonicalError({ code: "PGRST301", message: "JWT expired: provider detail" });
  assert.deepEqual(result, { status: 401, error: "unauthorized" });
});

test("family authorization failures become a stable 403", () => {
  assert.deepEqual(
    classifyCanonicalError({ code: "PT404", message: "NOT_FOUND", details: "internal" }),
    { status: 403, error: "not_authorized" },
  );
  assert.deepEqual(
    classifyCanonicalError({ code: "PT403", message: "FORBIDDEN" }),
    { status: 403, error: "not_authorized" },
  );
});

test("canonical validation failures do not expose SQL messages", () => {
  assert.deepEqual(
    classifyCanonicalError({ code: "PT409", message: "CONFLICT_STATE", details: "private detail" }),
    { status: 400, error: "invalid_request" },
  );
});
