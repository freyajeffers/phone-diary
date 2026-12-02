import { test } from "node:test";
import assert from "node:assert/strict";
import { browserLabel } from "../src/views.js";

const cases = [
  ["Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36", "Chrome"],
  ["Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chromium/131.0.0.0 Safari/537.36", "Chromium"],
  ["Mozilla/5.0 HeadlessChrome/131.0.0.0 Safari/537.36", "Chromium"],
  ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 CriOS/131.0.6778.69 Mobile/15E148 Safari/604.1", "Chrome on iPhone"],
  ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 FxiOS/131.0 Mobile/15E148 Safari/605.1.15", "Firefox on iPhone"],
  ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 EdgiOS/131.0.2903.70 Mobile/15E148 Safari/605.1.15", "Microsoft Edge on iPhone"],
  ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 OPiOS/12.0.0.0 Mobile/15E148 Safari/9537.53", "Opera on iPhone"],
  ["Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36", "Chrome on Android"],
  ["Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 wv", "Android WebView"],
  ["Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 SamsungBrowser/27.0", "Samsung Internet"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 OPR/86.0.0.0", "Opera on Android"],
  ["Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0", "Microsoft Edge"],
  ["Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0", "Firefox"],
  ["Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15", "Safari"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 YaBrowser/24.10.3.100.00", "Yandex Browser"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 Vivaldi/6.9.3447.54", "Vivaldi"],
  ["Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36 Brave/1.73.101", "Brave"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 DuckDuckGo/5", "DuckDuckGo"],
  ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148 Instagram 360.0.0.0.0", "Instagram in-app browser"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Version/4.0 Chrome/131.0.0.0 Mobile Safari/537.36; wv FB_IAB/FB4A", "Facebook in-app browser"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 Line/14.20.0", "LINE in-app browser"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 UCBrowser/13.4.2.1305", "UC Browser"],
  ["Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36 HuaweiBrowser/15.0.8.302", "Huawei Browser"],
  ["", "Browser not identified"],
  ["SomeBot/1.0", "Other browser"],
];

test("browser labels cover common desktop, mobile, embedded, and in-app user agents", () => {
  for (const [userAgent, expected] of cases) {
    assert.equal(browserLabel(userAgent), expected, userAgent);
  }
});
