/// Single source of truth for the product name used across the desktop UI.
/// Change the name here and every visible label follows.
export const APP_NAME = "iTunes";

/// First letter of the product name, used by the compact brand mark.
export const APP_MARK = APP_NAME.charAt(0);

/// Prefix for everything this app persists in localStorage.
const STORAGE_PREFIX = `${APP_NAME.toLowerCase()}.`;

/// Namespaced localStorage key, e.g. storageKey("volume") → "itunes.volume".
export const storageKey = (name: string) => `${STORAGE_PREFIX}${name}`;

/// Prefix used before the rename to the current product name.
const LEGACY_STORAGE_PREFIX = "aurora.";

/// Copies preferences saved under the old name so a rename does not reset the
/// tab, volume, filters and other remembered UI state.  Runs once at startup.
export function migrateLegacyStorage() {
  try {
    const keys: string[] = [];
    for (let i = 0; i < localStorage.length; i += 1) {
      const key = localStorage.key(i);
      if (key && key.startsWith(LEGACY_STORAGE_PREFIX)) keys.push(key);
    }
    for (const key of keys) {
      const next = storageKey(key.slice(LEGACY_STORAGE_PREFIX.length));
      const value = localStorage.getItem(key);
      if (value !== null && localStorage.getItem(next) === null) {
        localStorage.setItem(next, value);
      }
    }
  } catch {
    // Private mode or a blocked storage backend: keep running with defaults.
  }
}
