// @ts-check
// The stylesheet, assembled in layer order. The split is by source size, not by cascade meaning.

import { BASE_CSS } from "./base.js";
import { COMPONENTS_A_CSS } from "./components-a.js";
import { COMPONENTS_B_CSS } from "./components-b.js";
import { LAYOUT_CSS, UTILITIES_CSS } from "./layout.js";
import { OVERRIDES_CSS } from "./overrides.js";

export const CSS = [
  BASE_CSS,
  LAYOUT_CSS,
  COMPONENTS_A_CSS,
  COMPONENTS_B_CSS,
  UTILITIES_CSS,
  OVERRIDES_CSS,
].join("");
