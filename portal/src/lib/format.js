// @ts-check

/** @param {string|Date|null|undefined} value */
/**
 * "in 15 minutes" — for a deadline that has not arrived. Deliberately not
 * relativeTime(): that answers "how long ago", and a code that expires in a quarter of
 * an hour is not a thing that happened.
 */
export function timeUntil(value) {
  if (!value) return "unknown";
  const seconds = Math.round((new Date(value).getTime() - Date.now()) / 1000);
  if (seconds <= 0) return "already expired";
  if (seconds < 60) return `in ${seconds} seconds`;
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) return minutes === 1 ? "in a minute" : `in ${minutes} minutes`;
  const hours = Math.round(minutes / 60);
  if (hours < 24) return hours === 1 ? "in an hour" : `in ${hours} hours`;
  const days = Math.round(hours / 24);
  return days === 1 ? "in a day" : `in ${days} days`;
}

export function relativeTime(value) {
  if (!value) return "never";
  const then = new Date(value).getTime();
  const seconds = Math.round((Date.now() - then) / 1000);
  // A future timestamp is not "just now": pairing and invite codes expire in the
  // future, and telling a parent a fresh code has expired is worse than saying nothing.
  if (seconds < 0) return timeUntil(value);
  if (seconds < 45) return "just now";
  if (seconds < 90) return "a minute ago";
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) return `${minutes} minutes ago`;
  const hours = Math.round(minutes / 60);
  if (hours < 24) return hours === 1 ? "an hour ago" : `${hours} hours ago`;
  const days = Math.round(hours / 24);
  return days === 1 ? "a day ago" : `${days} days ago`;
}

/** @param {string|Date} value */
export function absoluteTime(value) {
  return new Date(value).toLocaleString("en-US", {
    dateStyle: "medium",
    timeStyle: "short",
  });
}

/** @param {number} seconds */
/**
 * Minutes rendered so they never read as nonsense. Rounding the *remainder* separately
 * produced "24h 60m" for 86 370 seconds: 59.5 minutes rounded to 60 while the hour
 * stayed put. Convert once — and floor, never round up, because this number is a claim
 * about a child's usage and overstating it is worse than understating it. Past a day,
 * say days: "25h 0m" is a number nobody converts in their head.
 */
export function duration(seconds) {
  const minutes = Math.max(0, Math.floor(Number(seconds) / 60));
  const days = Math.floor(minutes / (60 * 24));
  const hours = Math.floor((minutes % (60 * 24)) / 60);
  const mins = minutes % 60;
  if (days > 0) return `${days}d ${hours}h`;
  if (hours > 0) return `${hours}h ${mins}m`;
  return `${mins}m`;
}

/** @param {string} text */
export function escapeHtml(text) {
  return String(text ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

/** @param {string|undefined} date */
/**
 * The calendar date in a named zone.
 *
 * The old version returned `toISOString().slice(0, 10)` — the UTC date — whatever the
 * name said. At 16:02 Pacific that is already tomorrow, so the device page asked for a
 * day the phone had not reported yet and showed "No usage reported" for a phone that had
 * reported 2h 15m that morning.
 */
export function todayInZone(timeZone, when = new Date()) {
  try {
    return new Intl.DateTimeFormat("en-CA", {
      timeZone: timeZone || undefined,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    }).format(when);
  } catch {
    // An unrecognised zone string must not take a page down; fall back to UTC.
    return when.toISOString().slice(0, 10);
  }
}

export function todayInLocalZone(date = undefined, timeZone = undefined) {
  const d = date ? new Date(date) : new Date();
  return todayInZone(timeZone, d);
}
