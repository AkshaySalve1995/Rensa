/* Rensa Companion - service worker.
 * Forwards progress to the tracker running on the same machine (loopback).
 */
'use strict';

const BRIDGE = 'http://127.0.0.1:47778/rensa/v1/progress';
const pending = new Map();

chrome.runtime.onMessage.addListener((msg) => {
  if (!msg || msg.type !== 'rensa:progress' || !msg.data) return;
  const key = msg.data.url + '|' + msg.data.episode;

  // Debounce so seeking / re-buffering doesn't spam the local tracker.
  if (pending.has(key)) clearTimeout(pending.get(key));
  pending.set(key, setTimeout(async () => {
    pending.delete(key);
    try {
      await fetch(BRIDGE, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          url: msg.data.url,
          title: msg.data.title || '',
          anilist_id: msg.data.anilist_id || null
        })
      });
    } catch (e) {
      // Tracker not running: keep the failure silent; user can retry.
    }
  }, 1500));
});
