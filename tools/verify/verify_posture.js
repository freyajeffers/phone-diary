/*
 * The monitor's RED P0 classification, recomputed offline in the page.
 *
 * The parent's dead-man monitor (`tools/witness/deadman_monitor.py`) decides RED from
 * things only it can see: the storage's own LastModified, per-object Object Lock
 * headers, the live bucket policy and the parent-owned state.json. An exported
 * verify-bundle.json carries the checkpoint bodies and the family digest, and nothing
 * else of that evidence. This file decides the rows of the contract's §1.3 table that a
 * bundle can decide, reports every other row as NOT CHECKED with the reason, and uses
 * the monitor's own severity vocabulary:
 *
 *     RED          any RED alert                  -> exit 1
 *     AMBER        only AMBER alerts              -> exit 0
 *     cannot-run   a body that is not a checkpoint -> exit 3
 *     GREEN        no alerts                      -> exit 0
 *
 * The bucket facts come from the parent, never from the watched host: an optional
 * posture record the parent produces from her own bucket (see posture.py `--collect`).
 * With no posture supplied the WORM rows read `not_checked`; with a posture record
 * that carries no policy they are RED, because a missing policy is not a pass.
 *
 * This is the browser half of `tools/verify/posture.py`; the Python half is the
 * reference and `tools/verify/fixtures/posture-cases.json` is asserted by both.
 *
 * The checkpoint schema is embedded here rather than imported: the monitor's tree is
 * standard-library Python and this page has no build step that could carry it across,
 * so `test_verify_html.mjs` compares this table with `checkpoint.CHECKPOINT_SCHEMA`
 * and fails if the two drift.
 */
(function (root) {
  "use strict";

  var core = root.PDVerify;

  var GREEN = "GREEN";
  var AMBER = "AMBER";
  var RED = "RED";

  var EXIT_OK = 0;
  var EXIT_RED = 1;
  var EXIT_CANNOT_RUN = 3;

  /* ------------------------------------------------------------------ the checkpoint schema */

  // KB-S0-5A2-contract.md §2.2 as data: the same table as checkpoint.CHECKPOINT_SCHEMA.
  // A small JSON-Schema subset (type, const, enum, pattern, minimum, maximum, required,
  // properties, items), validated below. It is a subset on purpose: the page has to run
  // on a parent's laptop with nothing installed.
  var SHA256_HEX = "^[0-9a-f]{64}$";
  var FAMILY_HEX = "^[0-9a-f]{16,64}$";
  var CHECKPOINT_SCHEMA = {
    type: "object",
    required: [
      "v",
      "family_id_sha256",
      "checkpoint_seq",
      "prev_checkpoint_sha256",
      "audit_seq",
      "audit_head_hash",
      "device_batch_heads",
      "anchored_at"
    ],
    properties: {
      v: { type: "integer", const: 2 },
      family_id_sha256: { type: "string", pattern: FAMILY_HEX },
      checkpoint_seq: { type: "integer", minimum: 1, maximum: 999999999999 },
      prev_checkpoint_sha256: { type: "string", pattern: SHA256_HEX },
      audit_seq: { type: "integer", minimum: 0 },
      audit_head_hash: { type: "string", pattern: SHA256_HEX },
      device_batch_heads: {
        type: "array",
        items: {
          type: "object",
          required: ["device_id_sha256", "last_sync_seq", "last_batch_sha256"],
          properties: {
            device_id_sha256: { type: "string", pattern: FAMILY_HEX },
            last_sync_seq: { type: "integer", minimum: 0 },
            last_batch_sha256: { type: "string", pattern: SHA256_HEX }
          }
        }
      },
      anchored_at: { type: "string", pattern: "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$" },
      device_chains_merkle_root: { type: "string", pattern: SHA256_HEX },
      latest_policy_sha256: { type: "string", pattern: SHA256_HEX },
      rekor_status: { type: "string", enum: ["anchored", "pending_retry"] },
      rekor_log_index: { type: ["integer", "null"] },
      rekor_entry_uuid: { type: ["string", "null"] },
      daily_counts: {
        type: "array",
        items: {
          type: "object",
          required: ["day", "events"],
          properties: {
            day: { type: "string", pattern: "^\\d{4}-\\d{2}-\\d{2}$" },
            events: { type: "integer", minimum: 0 }
          }
        }
      },
      membership_set_sha256: { type: "string", pattern: SHA256_HEX },
      emergency_stop_devices: { type: "array", items: { type: "string", pattern: FAMILY_HEX } },
      retired_device_ids: { type: "array", items: { type: "string", pattern: FAMILY_HEX } },
      unembedded_event_count: { type: "integer", minimum: 0 }
    }
  };

  function typeMatches(value, name) {
    if (name === "integer") return typeof value === "number" && Number.isInteger(value);
    if (name === "null") return value === null;
    if (name === "array") return Array.isArray(value);
    if (name === "object") return value !== null && typeof value === "object" && !Array.isArray(value);
    return typeof value === name;
  }

  function schemaErrors(value, schema, path) {
    var errors = [];
    var expected = schema.type;
    if (expected !== undefined) {
      var names = Array.isArray(expected) ? expected : [expected];
      if (!names.some(function (name) { return typeMatches(value, name); })) {
        return [path + ": expected " + names.join("|")];
      }
    }
    if (schema.const !== undefined && value !== schema.const) errors.push(path + ": must be " + JSON.stringify(schema.const));
    if (schema.enum !== undefined && schema.enum.indexOf(value) < 0) errors.push(path + ": must be one of " + schema.enum.join(","));
    if (typeof value === "string" && schema.pattern !== undefined && !new RegExp(schema.pattern).test(value)) {
      errors.push(path + ": " + JSON.stringify(value) + " does not match " + schema.pattern);
    }
    if (typeof value === "number" && schema.minimum !== undefined && value < schema.minimum) {
      errors.push(path + ": " + value + " is below the minimum " + schema.minimum);
    }
    if (typeof value === "number" && schema.maximum !== undefined && value > schema.maximum) {
      errors.push(path + ": " + value + " is above the maximum " + schema.maximum);
    }
    if (value && typeof value === "object" && !Array.isArray(value)) {
      (schema.required || []).forEach(function (name) {
        if (!Object.prototype.hasOwnProperty.call(value, name)) errors.push(path + ": missing required field " + name);
      });
      var properties = schema.properties || {};
      Object.keys(properties).forEach(function (name) {
        if (Object.prototype.hasOwnProperty.call(value, name)) {
          errors = errors.concat(schemaErrors(value[name], properties[name], path + "." + name));
        }
      });
    }
    if (Array.isArray(value) && schema.items) {
      value.forEach(function (item, index) {
        errors = errors.concat(schemaErrors(item, schema.items, path + "[" + index + "]"));
      });
    }
    return errors;
  }

  function checkpointSchemaErrors(body) {
    return schemaErrors(body, CHECKPOINT_SCHEMA, "$");
  }

  /* ------------------------------------------------------------------ the table */

  // Rows of the contract's §1.3 table this verifier can decide, in the order they are
  // reported. The code and severity are the monitor's own vocabulary; no new code is
  // invented here.
  var CHECKS = [
    ["MONITOR_CANNOT_RUN", AMBER, "a checkpoint body fails the §2.2 schema or names another family, so nothing after it was compared"],
    ["WORM_LOCK_UNVERIFIED", RED, "the bucket's Object Lock is absent, GOVERNANCE, or shorter than 90 days"],
    ["WORM_OBJECT_RETENTION_MISSING", RED, "the newest object carries no COMPLIANCE retention metadata"],
    ["WORM_OBJECT_RETENTION_EXPIRED", RED, "the newest object's retain_until is in the past"],
    ["WORM_TOKEN_OVERBROAD", RED, "the bucket policy is missing, empty, grants a destructive action, or writes outside the family's two prefixes"],
    ["CHECKPOINT_GAP_OR_FORK", RED, "a checkpoint slot is skipped, repeated, rewritten, or does not link to the one before it"],
    ["AUDIT_HISTORY_FORK_DETECTED", RED, "audit_seq decreased between checkpoints, or held while audit_head_hash changed"],
    ["DEVICE_BATCH_ROLLBACK_OR_FORK", RED, "a device's last_sync_seq went backwards, or held with a different last_batch_sha256"],
    ["EMERGENCY_STOP_COLLECTION", RED, "the newest checkpoint's emergency_stop_devices is non-empty"],
    ["MEMBERSHIP_SET_CHANGED", RED, "membership_set_sha256 changed between two checkpoints"],
    ["REKOR_PENDING_RETRY_EXCEEDED", RED, "more than 6 consecutive checkpoints carry rekor_status pending_retry"],
    ["REKOR_DIGEST_MISMATCH", RED, "an embedded rekor_entry fails its SET, or attests a digest other than its checkpoint's"]
  ];

  // §1.3 rows a bundle cannot decide, and why.
  var NOT_CHECKED = [
    ["WITNESS_STARTING", "it ages an empty window against first_run_at, which lives in the parent's state"],
    ["WITNESS_NEVER_STARTED", "it ages an empty window against first_run_at, which lives in the parent's state"],
    ["WITNESS_SILENT", "it ages objects against the storage's LastModified, which a bundle does not carry"],
    ["WITNESS_RESTORED", "it compares freshness stages held in the parent's state"],
    ["CHECKPOINT_FUTURE_DATED", "it compares anchored_at with the storage timestamp"],
    ["CHECKPOINT_REGRESSION", "it compares the newest seq with state.json, which lives in the parent's account"],
    ["DEVICE_DISAPPEARED_FROM_WITNESS", "it needs the monitor's active_device_ids history and the newest retired_device_ids"],
    ["REKOR_UPSTREAM_UNREACHABLE", "the offline verifier makes no network request by construction"],
    ["MONITOR_NOTIFY_FAILED", "there is no delivery sink here"],
    ["WITNESS_WEEKLY_ALL_CLEAR", "there is no schedule here"]
  ];

  var SENTENCES = {
    MONITOR_CANNOT_RUN: "A checkpoint in this bundle is not a checkpoint, so the classification stopped there.",
    WORM_LOCK_UNVERIFIED: "The bucket does not prove it is immutable.",
    WORM_OBJECT_RETENTION_MISSING: "The newest checkpoint is not held under Object Lock.",
    WORM_OBJECT_RETENTION_EXPIRED: "The newest checkpoint's retention window has already passed.",
    WORM_TOKEN_OVERBROAD: "The server's bucket token can do more than append to its own prefixes.",
    CHECKPOINT_GAP_OR_FORK: "The checkpoint chain is not a single unbroken sequence.",
    AUDIT_HISTORY_FORK_DETECTED: "The audit log history was rewritten or truncated between checkpoints.",
    DEVICE_BATCH_ROLLBACK_OR_FORK: "A device's stream went backwards or forked.",
    EMERGENCY_STOP_COLLECTION: "A phone invoked the emergency stop; collection is halted until a parent resumes it.",
    MEMBERSHIP_SET_CHANGED: "The set of people in this family changed between checkpoints.",
    REKOR_PENDING_RETRY_EXCEEDED: "Checkpoints have not been anchored in the public log for too long.",
    REKOR_DIGEST_MISMATCH: "An embedded transparency-log entry does not verify or names another checkpoint."
  };

  var PENDING_RETRY_LIMIT = 6;
  var RETENTION_FLOOR_DAYS = 90;
  var POSTURE_VERSION = 1;

  // Mirrors worm_store.DESTRUCTIVE_ACTIONS, held to it by the contract test in Python and
  // by the page test through the posture fixture cases.
  var DESTRUCTIVE_ACTIONS = [
    "s3:DeleteObject",
    "s3:DeleteObjectVersion",
    "s3:DeleteObjectTagging",
    "s3:PutObjectAcl",
    "s3:PutObjectVersionAcl",
    "s3:PutObjectTagging",
    "s3:PutBucketPolicy",
    "s3:PutBucketObjectLockConfiguration",
    "s3:PutBucketVersioning",
    "s3:PutLifecycleConfiguration",
    "s3:BypassGovernanceRetention",
    "s3:*",
    "*"
  ];

  /* ------------------------------------------------------------------ helpers */

  function alert(code, severity, detail) {
    return {
      code: code,
      severity: severity,
      sentence: SENTENCES[code] || code,
      detail: detail || ""
    };
  }

  function asList(value) {
    if (value && typeof value === "object" && !Array.isArray(value)) return [value];
    return Array.isArray(value) ? value : [];
  }

  function instant(value) {
    if (typeof value !== "string" || !value) return null;
    var parsed = Date.parse(value.replace("Z", "+00:00"));
    return Number.isFinite(parsed) ? parsed : null;
  }

  function withinPrefix(resource, prefix) {
    if (typeof resource !== "string") return false;
    var slash = resource.indexOf("/");
    if (slash < 0) return false;
    if (resource.slice(0, slash).indexOf("arn:aws:s3:::") !== 0) return false;
    return resource.slice(slash + 1).indexOf(prefix) === 0;
  }

  /**
   * The write-token rule, per family prefix. A statement is scoped only when every
   * resource it can write to is inside `checkpoints/<family>/` or `backups/<family>/`
   * (contract §3.3). Deliberately stricter than worm_store.check_write_scope, which
   * accepts a statement when any one resource is scoped.
   */
  function checkWriteScope(policy, familyHash) {
    if (!policy || typeof policy !== "object" || Array.isArray(policy)) return ["bucket_policy_unreadable"];
    var statements = asList(policy.Statement);
    if (!statements.length) return ["bucket_policy_empty"];
    var prefixes = ["checkpoints/" + familyHash + "/", "backups/" + familyHash + "/"];
    var findings = [];
    statements.forEach(function (statement, index) {
      if (!statement || typeof statement !== "object" || statement.Effect !== "Allow") return;
      var actions = typeof statement.Action === "string" ? [statement.Action] : statement.Action;
      if (!Array.isArray(actions)) return;
      var writable = actions.filter(function (action) {
        return String(action).indexOf("PutObject") >= 0 || String(action) === "*";
      });
      var destructive = [];
      actions.forEach(function (action) {
        if (DESTRUCTIVE_ACTIONS.indexOf(String(action)) >= 0 && destructive.indexOf(String(action)) < 0) {
          destructive.push(String(action));
        }
      });
      destructive.sort();
      if (destructive.length) findings.push("statement_" + index + "_destructive:" + destructive.join(","));
      if (!writable.length) return;
      var resources = typeof statement.Resource === "string" ? [statement.Resource] : statement.Resource;
      if (!Array.isArray(resources) || !resources.length) {
        findings.push("statement_" + index + "_no_resource");
        return;
      }
      var outside = resources.filter(function (resource) {
        return !prefixes.some(function (prefix) { return withinPrefix(resource, prefix); });
      });
      if (outside.length) findings.push("statement_" + index + "_outside_scoped_prefixes:" + outside.join(","));
    });
    return findings;
  }

  function families(bundle, bodies, posture) {
    var sources = [];
    var family = bundle.family;
    if (family && typeof family === "object" && typeof family.family_id_sha256 === "string") {
      sources.push(["bundle", family.family_id_sha256]);
    }
    bodies.forEach(function (body) {
      if (typeof body.family_id_sha256 === "string") sources.push(["checkpoint", body.family_id_sha256]);
    });
    if (posture && typeof posture.family_id_sha256 === "string") sources.push(["posture", posture.family_id_sha256]);
    var distinct = [];
    sources.forEach(function (pair) {
      if (distinct.indexOf(pair[1]) < 0) distinct.push(pair[1]);
    });
    distinct.sort();
    if (distinct.length > 1) {
      return {
        familyHash: distinct[0],
        problem:
          "the family digest is not one value: " +
          sources.map(function (pair) { return pair[0] + " " + pair[1].slice(0, 16) + "…"; }).join(", ")
      };
    }
    return { familyHash: distinct.length ? distinct[0] : "", problem: "" };
  }

  /* ------------------------------------------------------------------ classify */

  /**
   * The RED P0 classification for one bundle (or checkpoint set).
   *
   * `options.posture` is the parent's bucket record, if any; `options.now` an ISO
   * instant for a replay; `options.logs` overrides the pinned transparency logs.
   */
  function classify(bundle, options) {
    var settings = options || {};
    var now = typeof settings.now === "string" ? settings.now : "";
    var posture = settings.posture && typeof settings.posture === "object" ? settings.posture : null;
    var alerts = [];
    var status = {};
    var details = {};
    CHECKS.forEach(function (row) { status[row[0]] = "pass"; });

    function fail(code, severity, detail) {
      alerts.push(alert(code, severity, detail));
      status[code] = "fail";
      (details[code] = details[code] || []).push(detail);
    }

    function skip(code, detail) {
      if (status[code] !== "pass") return;
      status[code] = "not_checked";
      (details[code] = details[code] || []).push(detail);
    }

    function finish() {
      var rows = CHECKS.map(function (row) {
        return {
          code: row[0],
          severity: row[1],
          status: status[row[0]],
          detail: (details[row[0]] || []).join("; ")
        };
      });
      var severity = alerts.some(function (item) { return item.severity === RED; })
        ? RED
        : alerts.length
          ? AMBER
          : GREEN;
      var cannotRun = alerts.some(function (item) { return item.code === "MONITOR_CANNOT_RUN"; });
      return {
        severity: severity,
        exit_code: cannotRun ? EXIT_CANNOT_RUN : severity === RED ? EXIT_RED : EXIT_OK,
        alerts: alerts,
        checks: rows,
        not_checked: NOT_CHECKED.map(function (pair) { return { rows: pair[0], reason: pair[1] }; })
      };
    }

    if (!bundle || typeof bundle !== "object" || Array.isArray(bundle)) {
      CHECKS.forEach(function (row) { skip(row[0], "the file is not a bundle object"); });
      alerts.push(alert("MONITOR_CANNOT_RUN", AMBER, "the file is not a bundle object"));
      return finish();
    }

    var records = (Array.isArray(bundle.witness_checkpoints) ? bundle.witness_checkpoints : [])
      .filter(function (item) { return item && typeof item === "object"; })
      .slice()
      .sort(function (left, right) { return (left.checkpoint_seq || 0) - (right.checkpoint_seq || 0); });
    var bodies = [];
    var schemaFailures = [];
    records.forEach(function (record) {
      var body = record.object;
      if (!body || typeof body !== "object") {
        schemaFailures.push("#" + record.checkpoint_seq + ": no object");
        return;
      }
      var errors = checkpointSchemaErrors(body);
      if (errors.length) {
        schemaFailures.push("#" + record.checkpoint_seq + ": " + errors[0]);
        return;
      }
      bodies.push(body);
      if (typeof record.slot === "number" && body.checkpoint_seq !== record.slot) {
        schemaFailures.push(record.name + ": the file names slot " + record.slot + " but the body says " + body.checkpoint_seq);
      }
    });

    if (!records.length || schemaFailures.length) {
      fail(
        "MONITOR_CANNOT_RUN",
        AMBER,
        schemaFailures.length ? schemaFailures.slice(0, 3).join("; ") : "the bundle contains no checkpoints to classify"
      );
      CHECKS.forEach(function (row) { skip(row[0], "the classification stopped at an unreadable checkpoint"); });
      status.MONITOR_CANNOT_RUN = "fail";
      return finish();
    }

    var family = families(bundle, bodies, posture);
    var familyHash = family.familyHash;
    if (family.problem) fail("MONITOR_CANNOT_RUN", AMBER, family.problem);

    /* -- WORM posture, supplied by the parent from her own bucket -------- */
    if (!posture) {
      ["WORM_LOCK_UNVERIFIED", "WORM_OBJECT_RETENTION_MISSING", "WORM_OBJECT_RETENTION_EXPIRED", "WORM_TOKEN_OVERBROAD"].forEach(
        function (code) { skip(code, "no posture record was supplied"); }
      );
    } else {
      if (family.problem) {
        skip("WORM_TOKEN_OVERBROAD", "the family digest is ambiguous");
      } else {
        var scope = familyHash ? checkWriteScope(posture.bucket_policy, familyHash) : ["bucket_policy_unreadable"];
        if (scope.length) fail("WORM_TOKEN_OVERBROAD", RED, scope.join("; "));
      }
      var lock = posture.object_lock;
      var problems = [];
      if (!lock || typeof lock !== "object") {
        problems.push("object_lock_absent");
      } else {
        if (lock.mode !== "COMPLIANCE") problems.push("lock_mode_" + (lock.mode || "absent"));
        if (typeof lock.retain_days !== "number" || lock.retain_days < RETENTION_FLOOR_DAYS) {
          problems.push("retention_" + (lock.retain_days === undefined ? "absent" : lock.retain_days) + "_below_" + RETENTION_FLOOR_DAYS + "_days");
        }
      }
      if (problems.length) fail("WORM_LOCK_UNVERIFIED", RED, problems.join("; "));
      var newest = posture.newest_object;
      if (!newest || typeof newest !== "object") {
        skip("WORM_OBJECT_RETENTION_MISSING", "the posture record names no newest object");
        skip("WORM_OBJECT_RETENTION_EXPIRED", "the posture record names no newest object");
      } else {
        var retention = String(newest.retention_mode || "").toUpperCase();
        if (retention !== "COMPLIANCE") fail("WORM_OBJECT_RETENTION_MISSING", RED, "mode=" + (retention || "missing"));
        var retainUntil = instant(newest.retain_until);
        var moment = instant(now);
        if (retainUntil !== null && moment !== null && retainUntil <= moment) {
          fail("WORM_OBJECT_RETENTION_EXPIRED", RED, "retain_until=" + newest.retain_until);
        }
      }
      var keys = posture.object_keys;
      if (Array.isArray(keys) && keys.length) {
        var pattern = /^checkpoints\/([0-9a-f]{16,64})\/chk_(\d{12,})\.json$/;
        var sequences = [];
        var bad = [];
        keys.forEach(function (key) {
          var match = pattern.exec(String(key));
          if (!match) bad.push(String(key));
          else sequences.push(Number(match[2]));
        });
        if (bad.length) fail("CHECKPOINT_GAP_OR_FORK", RED, "keys outside the checkpoint shape: " + bad.slice(0, 3).join(", "));
        var unique = {};
        sequences.forEach(function (sequence) { unique[sequence] = true; });
        if (sequences.length !== Object.keys(unique).length) {
          fail("CHECKPOINT_GAP_OR_FORK", RED, "two objects share one checkpoint slot");
        }
        if (!family.problem) {
          keys.forEach(function (key) {
            var match = pattern.exec(String(key));
            if (match && familyHash && match[1] !== familyHash) fail("CHECKPOINT_GAP_OR_FORK", RED, key + " names another family");
          });
        }
      }
    }

    /* -- the chain: slots, links, audit monotonicity ---------------------- */
    var previous = null;
    var seenSlots = {};
    records.forEach(function (record) {
      var body = record.object;
      if (!body || typeof body !== "object") return;
      var sequence = body.checkpoint_seq;
      var digest = core.canonicalSha256(body);
      if (typeof sequence === "number") {
        if (Object.prototype.hasOwnProperty.call(seenSlots, sequence)) {
          var same = seenSlots[sequence] === digest;
          fail("CHECKPOINT_GAP_OR_FORK", RED, "slot #" + sequence + " appears twice (" + (same ? "identical copy" : "rewritten with different contents") + ")");
        } else {
          seenSlots[sequence] = digest;
        }
      }
      if (previous) {
        var earlier = previous.checkpoint_seq;
        if (typeof sequence === "number" && typeof earlier === "number" && sequence !== earlier + 1) {
          fail("CHECKPOINT_GAP_OR_FORK", RED, earlier + " -> " + sequence);
        }
        if (body.prev_checkpoint_sha256 !== previous._digest) {
          fail("CHECKPOINT_GAP_OR_FORK", RED, "#" + sequence + " does not link to #" + earlier);
        }
        var nowSeq = Number(body.audit_seq || 0);
        var beforeSeq = Number(previous.audit_seq || 0);
        if (nowSeq < beforeSeq) {
          fail("AUDIT_HISTORY_FORK_DETECTED", RED, "audit_seq " + beforeSeq + " -> " + nowSeq);
        } else if (nowSeq === beforeSeq && body.audit_head_hash !== previous.audit_head_hash) {
          fail("AUDIT_HISTORY_FORK_DETECTED", RED, "audit head changed at audit_seq " + nowSeq);
        }
      }
      previous = {};
      Object.keys(body).forEach(function (key) { previous[key] = body[key]; });
      previous._digest = digest;
    });

    /* -- devices: rollback, fork, emergency stop, membership ------------- */
    var lastHeads = {};
    bodies.forEach(function (body) {
      var heads = body.device_batch_heads;
      if (!Array.isArray(heads)) return;
      heads.forEach(function (head) {
        if (!head || typeof head !== "object") return;
        var device = String(head.device_id_sha256);
        var known = lastHeads[device];
        if (known) {
          var seq = Number(head.last_sync_seq || 0);
          if (seq < Number(known.last_sync_seq || 0)) {
            fail("DEVICE_BATCH_ROLLBACK_OR_FORK", RED, "device " + device.slice(0, 12) + "… " + known.last_sync_seq + " -> " + seq);
          } else if (seq === Number(known.last_sync_seq || 0) && head.last_batch_sha256 !== known.last_batch_sha256) {
            fail("DEVICE_BATCH_ROLLBACK_OR_FORK", RED, "device " + device.slice(0, 12) + "… two batches at local_seq " + seq);
          }
        }
        lastHeads[device] = head;
      });
    });
    if (bodies.length) {
      (bodies[bodies.length - 1].emergency_stop_devices || []).forEach(function (device) {
        fail("EMERGENCY_STOP_COLLECTION", RED, "device " + String(device).slice(0, 12) + "…");
      });
      var previousMembership = "";
      bodies.forEach(function (body) {
        var membership = String(body.membership_set_sha256 || "");
        if (membership && previousMembership && membership !== previousMembership) {
          fail("MEMBERSHIP_SET_CHANGED", RED, previousMembership.slice(0, 16) + "… -> " + membership.slice(0, 16) + "…");
        }
        if (membership) previousMembership = membership;
      });
    }

    /* -- Rekor: the pending-retry streak, and the embedded entry --------- */
    var streak = 0;
    for (var index = bodies.length - 1; index >= 0; index -= 1) {
      if (String(bodies[index].rekor_status || "anchored") === "pending_retry") streak += 1;
      else break;
    }
    if (streak > PENDING_RETRY_LIMIT) {
      fail("REKOR_PENDING_RETRY_EXCEEDED", RED, streak + " consecutive unanchored checkpoints");
    }
    var newestBody = bodies.length ? bodies[bodies.length - 1] : null;
    if (newestBody && newestBody.rekor_entry && typeof newestBody.rekor_entry === "object") {
      var entry = newestBody.rekor_entry;
      var verdict = core.verifyEntrySet(entry, settings.logs);
      if (!verdict.ok) {
        fail("REKOR_DIGEST_MISMATCH", RED, verdict.reason);
      } else {
        var anchored = "";
        try {
          anchored = core.artifactDigest(entry);
        } catch (error) {
          fail("REKOR_DIGEST_MISMATCH", RED, "entry unreadable: " + error.message);
        }
        if (anchored && anchored !== core.canonicalSha256(newestBody)) {
          fail("REKOR_DIGEST_MISMATCH", RED, "the entry is about a different checkpoint");
        }
      }
    }

    return finish();
  }

  root.PDPosture = {
    CHECKS: CHECKS,
    NOT_CHECKED: NOT_CHECKED,
    SENTENCES: SENTENCES,
    CHECKPOINT_SCHEMA: CHECKPOINT_SCHEMA,
    DESTRUCTIVE_ACTIONS: DESTRUCTIVE_ACTIONS,
    PENDING_RETRY_LIMIT: PENDING_RETRY_LIMIT,
    RETENTION_FLOOR_DAYS: RETENTION_FLOOR_DAYS,
    POSTURE_VERSION: POSTURE_VERSION,
    checkpointSchemaErrors: checkpointSchemaErrors,
    checkWriteScope: checkWriteScope,
    classify: classify
  };
})(typeof globalThis !== "undefined" ? globalThis : this);
