// @ts-check
// Shared origin helper for Zero-Touch provisioning QR payloads.

import { config } from "../env.js";
import { validatePublicUrl } from "../lib/public-url.js";

/**
 * The origin a QR should name: the public name when set, the request's own otherwise.
 *
 * @param {any} c
 * @param {Pick<typeof config, "publicUrl" | "publicAllowedHosts" | "publiclyServed" | "allowedHosts">} [cfg]
 * @returns {string}
 */
export function portalOrigin(c, cfg = config) {
  if (
    cfg.publicUrl &&
    validatePublicUrl(cfg.publicUrl, {
      allowedHosts: cfg.publicAllowedHosts,
      allowedSchemes: cfg.publiclyServed ? ["https"] : ["http", "https"],
    })
  ) {
    return cfg.publicUrl;
  }
  try {
    const origin = new URL(c.req.url).origin;
    return validatePublicUrl(origin, {
      allowedHosts: cfg.allowedHosts,
      allowedSchemes: ["http", "https"],
    })
      ? origin
      : "";
  } catch {
    return "";
  }
}
