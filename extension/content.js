/* Rensa Companion - content script.
 * Reads only page metadata already visible in the browser. It never reads,
 * intercepts, downloads, or proxies video data.
 */
(function () {
  'use strict';

  const ID_RE = /^[A-Za-z0-9_-]{10,128}$/;
  const ANILIST_RE = /anilist\.co\/anime\/(\d+)/;

  function parse() {
    const u = new URL(location.href);
    const host = u.hostname.replace(/^www\./, '').toLowerCase();
    const allowed = ['miruro.to','miruro.tv','miruro.bz','miruro.cx',
                     'miruro.pw','miruro.ws','miruro.ru','miruro.com'];
    if (!allowed.includes(host)) return null;
    const parts = u.pathname.split('/').filter(Boolean);
    if (parts.length < 4 || parts[0] !== 'watch') return null;
    if (!ID_RE.test(parts[1])) return null;
    const ep = Number(u.searchParams.get('ep'));
    if (!Number.isInteger(ep) || ep < 1 || ep > 100000) return null;

    const h1 = document.querySelector('h1 a, h2');
    const title = (h1 && h1.textContent || '').trim().slice(0, 300);
    const links = Array.from(document.querySelectorAll('a[href]'))
      .map(a => a.href).join(' ');
    const anilistMatch = ANILIST_RE.exec(links);
    return {
      url: location.href,
      episode: ep,
      title: title,
      anilist_id: anilistMatch ? Number(anilistMatch[1]) : null
    };
  }

  let lastSent = '';
  function report() {
    const data = parse();
    if (!data) return;
    const key = data.url;
    if (key === lastSent) return;
    lastSent = key;
    chrome.runtime.sendMessage({ type: 'rensa:progress', data: data });
  }

  // Report when the user actually starts playback, not merely on page load.
  document.addEventListener('playing', (event) => {
    if (event.target instanceof HTMLVideoElement) report();
  }, true);

  // Miruro is an SPA: catch URL changes via history API hooks.
  const origPush = history.pushState;
  history.pushState = function () {
    const result = origPush.apply(this, arguments);
    setTimeout(report, 50);
    return result;
  };
  window.addEventListener('popstate', () => setTimeout(report, 50));
})();
