import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import test from "node:test";

import {
  DEFAULT_WEB_FILTER_CATEGORIES,
  WEB_FILTER_CATEGORIES,
  defaultWebFilterPolicy,
  isValidDomain,
  normalizeDomain,
  readWebFilterProblems,
  webFilterDefaults,
  webFilterFromEditorFields,
} from "../src/lib/policy-editor.js";
import { blockingFindings, lintPolicy, lintPolicyChange } from "../src/lib/policy-linter.js";
import { advancedPolicyPage } from "../src/views/pages-policy.js";
import { domainsFieldsHtml } from "../src/views/policy-forms.js";
import { timeRequestTriage } from "../src/views/time-requests.js";

const SCHEMA_PATH = resolve(import.meta.dirname, "../../contracts/policy.schema.json");

function elementText(html, tag, attr) {
  const start = html.indexOf(`<${tag} ${attr}`);
  assert.notEqual(start, -1, `expected <${tag} ${attr}...>`);
  const openEnd = html.indexOf(">", start);
  const close = html.indexOf(`</${tag}>`, openEnd + 1);
  assert.notEqual(openEnd, -1);
  assert.notEqual(close, -1);
  return html.slice(openEnd + 1, close);
}

test("policy.schema.json defines web_filter on rules and device_owner with domain and category constraints", () => {
  const schema = JSON.parse(readFileSync(SCHEMA_PATH, "utf8"));
  assert.equal(schema.properties.rules.properties.web_filter.$ref, "#/$defs/webFilter");
  assert.equal(schema.$defs.deviceOwner.properties.web_filter.$ref, "#/$defs/webFilter");
  assert.equal(schema.$defs.webFilter.additionalProperties, false);
  assert.deepEqual(schema.$defs.webFilter.properties.categories.items.enum, [...WEB_FILTER_CATEGORIES]);
  assert.equal(schema.$defs.webFilter.properties.allow_domains.maxItems, 200);
  assert.equal(schema.$defs.webFilter.properties.block_domains.maxItems, 200);
});

test("domain normalization and validation accept hostnames and reject URLs, IPs, and wildcards", () => {
  assert.equal(normalizeDomain("  Example.ORG. "), "example.org");
  assert.equal(normalizeDomain(".sub.domain.co.uk."), "sub.domain.co.uk");

  assert.equal(isValidDomain("wikipedia.org"), true);
  assert.equal(isValidDomain("sub-1.khanacademy.org"), true);
  assert.equal(isValidDomain("https://example.org"), false);
  assert.equal(isValidDomain("example.org/path"), false);
  assert.equal(isValidDomain("*.example.org"), false);
  assert.equal(isValidDomain("192.168.1.1"), false);
  assert.equal(isValidDomain("localhost"), false);
});

test("webFilterDefaults reads rules.web_filter, falls back to device_owner.web_filter, and defaults safely", () => {
  const empty = webFilterDefaults({});
  assert.equal(empty.enabled, false);
  assert.deepEqual(empty.categories, [...DEFAULT_WEB_FILTER_CATEGORIES]);
  assert.deepEqual(empty.allow_domains, []);
  assert.deepEqual(empty.block_domains, []);

  const fromRules = webFilterDefaults({
    rules: {
      web_filter: {
        enabled: true,
        categories: ["adult", "social_media", "unknown_cat"],
        allow_domains: ["Wikipedia.org", "wikipedia.org"],
        block_domains: ["bad.example"],
      },
    },
  });
  assert.equal(fromRules.enabled, true);
  assert.deepEqual(fromRules.categories, ["adult", "social_media"]);
  assert.deepEqual(fromRules.allow_domains, ["wikipedia.org"]);
  assert.deepEqual(fromRules.block_domains, ["bad.example"]);

  const fromOwner = webFilterDefaults({
    device_owner: {
      web_filter: {
        enabled: true,
        categories: ["gambling"],
        allow_domains: [],
        block_domains: ["bet.example"],
      },
    },
  });
  assert.equal(fromOwner.enabled, true);
  assert.deepEqual(fromOwner.categories, ["gambling"]);
  assert.deepEqual(fromOwner.block_domains, ["bet.example"]);
});

test("webFilterFromEditorFields parses Domains form fields and readWebFilterProblems flags invalid entries", () => {
  const form = new URLSearchParams();
  form.set("web_filter_present", "1");
  form.set("web_filter_enabled", "on");
  form.append("web_filter_category", "adult");
  form.append("web_filter_category", "malware");
  form.append("web_filter_category", "not_a_real_category");
  form.set("web_filter_allow_domains", "Wikipedia.ORG\nkhanacademy.org\nwikipedia.org");
  form.set("web_filter_block_domains", "gamble.example, social.example");

  assert.deepEqual(readWebFilterProblems(form), []);

  const updated = webFilterFromEditorFields({ rules: { apps: [] } }, form);
  assert.deepEqual(updated.rules.web_filter, {
    enabled: true,
    categories: ["adult", "malware"],
    allow_domains: ["wikipedia.org", "khanacademy.org"],
    block_domains: ["gamble.example", "social.example"],
  });

  // Invalid domain surfaces an inline problem.
  const badForm = new URLSearchParams();
  badForm.set("web_filter_present", "1");
  badForm.set("web_filter_block_domains", "https://bad.example/path");
  const problems = readWebFilterProblems(badForm);
  assert.equal(problems.length, 1);
  assert.equal(problems[0].field, "web_filter_block_domains");

  // Limits-only form without web_filter_present leaves existing web_filter untouched.
  const limitsOnly = new URLSearchParams();
  limitsOnly.set("section", "limits");
  const preserved = webFilterFromEditorFields(updated, limitsOnly);
  assert.deepEqual(preserved.rules.web_filter, updated.rules.web_filter);
});

test("defaultWebFilterPolicy resets categories and clears custom lists", () => {
  const defaults = defaultWebFilterPolicy(true);
  assert.deepEqual(defaults, {
    enabled: true,
    categories: ["adult", "gambling", "malware"],
    allow_domains: [],
    block_domains: [],
  });
});

test("domainsFieldsHtml and advancedPolicyPage render Domains section, checkboxes, textareas, and Restore defaults", () => {
  const body = {
    rules: {
      apps: [],
      exceptions: [{ kind: "emergency_calling" }],
      web_filter: {
        enabled: true,
        categories: ["adult", "gaming"],
        allow_domains: ["wikipedia.org"],
        block_domains: ["blocked.example"],
      },
    },
  };
  const html = domainsFieldsHtml(body, { restoredDefaults: true });
  assert.match(html, /<legend>Domains<\/legend>/);
  assert.match(html, /name="web_filter_present" value="1"/);
  assert.match(html, /name="web_filter_enabled"[^>]*checked/);
  assert.match(html, /name="web_filter_category" value="adult"[^>]*checked/);
  assert.match(html, /name="web_filter_category" value="gaming"[^>]*checked/);
  assert.equal(elementText(html, "textarea", 'id="web_filter_allow_domains"'), "wikipedia.org");
  assert.equal(elementText(html, "textarea", 'id="web_filter_block_domains"'), "blocked.example");
  assert.match(html, /name="web_filter_action" value="restore_defaults"/);
  assert.match(html, /Restore defaults/);
  assert.match(html, /Default domain filter settings are previewed below/);

  const page = advancedPolicyPage({
    device: { id: "dev-1", nickname: "Maya's phone", info: {} },
    policy: { current_revision: 3 },
    revision: { revision: 3, body },
    family: { id: "fam-1", name: "Jeffers" },
    email: "parent@example.test",
    csrf: "tok-123",
  });
  assert.match(page, /id="domains"/);
  assert.match(page, /name="web_filter_action" value="restore_defaults"/);
});

test("policy-linter blocks web_filter + third-party Always-On VPN and warns on custom Private DNS", () => {
  const conflictVpn = {
    rules: {
      web_filter: { enabled: true, categories: ["adult"], allow_domains: [], block_domains: [] },
    },
    device_owner: {
      always_on_vpn: {
        package: "com.example.vpn",
        signer_sha256: "a".repeat(64),
      },
    },
  };
  const vpnFindings = lintPolicy(conflictVpn);
  const vpnBlock = vpnFindings.find((f) => f.code === "WEB_FILTER_CONFLICTS_WITH_VPN");
  assert.ok(vpnBlock);
  assert.equal(vpnBlock.severity, "block");
  assert.equal(blockingFindings(lintPolicyChange(conflictVpn, null)).some((f) => f.code === "WEB_FILTER_CONFLICTS_WITH_VPN"), true);

  // Pinning Phone Diary's own package does NOT conflict with web_filter.
  const selfVpn = {
    rules: {
      web_filter: { enabled: true, categories: ["adult"], allow_domains: [], block_domains: [] },
    },
    device_owner: {
      always_on_vpn: {
        package: "com.jeffers.phonediary",
        signer_sha256: "a".repeat(64),
      },
    },
  };
  assert.equal(lintPolicy(selfVpn).some((f) => f.code === "WEB_FILTER_CONFLICTS_WITH_VPN"), false);

  // Custom Private DNS with web_filter enabled produces a warning (not a block).
  const conflictDns = {
    rules: {
      web_filter: { enabled: true, categories: ["adult"], allow_domains: [], block_domains: [] },
    },
    device_owner: {
      private_dns_host: "dns.quad9.net",
    },
  };
  const dnsFindings = lintPolicy(conflictDns);
  const dnsWarn = dnsFindings.find((f) => f.code === "WEB_FILTER_CONFLICTS_WITH_PRIVATE_DNS");
  assert.ok(dnsWarn);
  assert.equal(dnsWarn.severity, "warn");

  // Disabled web_filter produces neither finding.
  const disabled = {
    rules: {
      web_filter: { enabled: false, categories: ["adult"], allow_domains: [], block_domains: [] },
    },
    device_owner: {
      private_dns_host: "dns.quad9.net",
      always_on_vpn: {
        package: "com.example.vpn",
        signer_sha256: "a".repeat(64),
      },
    },
  };
  assert.equal(lintPolicy(disabled).some((f) => f.code.startsWith("WEB_FILTER_")), false);
});

test("timeRequestTriage renders website unblock requests alongside app time requests", () => {
  const html = timeRequestTriage({
    asks: [
      {
        id: "req-web-1",
        device_id: "dev-1",
        package_name: "web:science.example.org",
        request_kind: "website_unblock",
        target_domain: "science.example.org",
        minutes_requested: 5,
        note: "Need this for biology homework",
        created_at: "2026-12-30T15:00:00Z",
      },
      {
        id: "req-app-1",
        device_id: "dev-1",
        package_name: "com.example.game",
        request_kind: "app_time",
        target_domain: null,
        minutes_requested: 15,
        note: "Finishing a level",
        created_at: "2026-12-30T15:05:00Z",
      },
    ],
    devices: [{ id: "dev-1", nickname: "Maya's phone" }],
    appLabels: new Map([["com.example.game", "Block Puzzle"]]),
    family: { id: "fam-1" },
    csrf: "csrf-tok",
    returnTo: "/f/fam-1/requests",
  });

  assert.equal(elementText(html, "td", 'data-label="App"'), "science.example.org");
  assert.match(html, /Website access/);
  assert.match(html, /value="allow_site"/);
  assert.match(html, /Allow site/);
  assert.match(html, /Need this for biology homework/);
  assert.match(html, /Block Puzzle/);
  assert.match(html, /\+15m/);
});
