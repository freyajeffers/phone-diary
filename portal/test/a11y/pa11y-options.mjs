// @ts-check
import pa11yConfig from "./pa11y.config.json" with { type: "json" };

/**
 * The single Pa11y policy for local, CI, and Compose runs. `ignore` is intentionally empty:
 * a future exception must be a named, reviewed selector in pa11y.config.json and explained
 * in docs/portal-accessibility-gate.md rather than hidden in one invocation.
 */
export const PA11Y_CONFIG = Object.freeze({ ...pa11yConfig });
