// Rahmen: Leiste unten, Start (Trends), Suche. Shorts liegt in shorts.js.
const App = (() => {
  const view = document.getElementById('view');
  const toastBox = document.getElementById('toast');
  let current = null, toastTimer = 0;

  function toast(text) {
    toastBox.textContent = text; toastBox.style.display = 'block';
    clearTimeout(toastTimer); toastTimer = setTimeout(() => toastBox.style.display = 'none', 3500);
  }
  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c])); }
  function length(sec) {
    if (!sec || sec < 0) return '';
    const h = Math.floor(sec / 3600), m = Math.floor(sec % 3600 / 60), s = sec % 60;
    return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(s).padStart(2, '0');
  }
  function views(n) {
    if (n == null || n < 0) return '';
    if (n >= 1e6) return (n / 1e6).toFixed(1).replace('.0', '') + ' Mio. Aufrufe';
    if (n >= 1e3) return Math.round(n / 1e3) + ' Tsd. Aufrufe';
    return n + ' Aufrufe';
  }

  function cards(list) {
    return list.filter(i => i.type === 'STREAM').map(i =>
      '<a class="card" href="#" data-url="' + esc(i.url) + '">' +
      '<div class="thumb" style="background-image:url(&quot;' + esc(i.thumbnail || '') + '&quot;)">' +
      (i.duration > 0 ? '<span class="len">' + length(i.duration) + '</span>' : '') + '</div>' +
      '<div class="meta"><div class="t">' + esc(i.name) + '</div><div class="s">' +
      esc([i.uploader, views(i.views)].filter(Boolean).join(' · ')) + '</div></div></a>').join('');
  }
  view.addEventListener('click', e => {
    const card = e.target.closest('.card');
    if (card) { e.preventDefault(); Motor.call('open', { url: card.dataset.url }).catch(err => toast(String(err.message || err))); }
  });

  function problem(box, text, again) {
    box.innerHTML = '<div class="note">' + text + '<br><button>Noch einmal</button></div>';
    box.querySelector('button').onclick = again;
  }

  function home() {
    view.className = '';
    view.innerHTML = '<div class="head">Trends</div><div id="list"><div class="note"><div class="spin" style="margin:0 auto"></div></div></div>';
    const box = view.querySelector('#list');
    Motor.call('trending').then(list => {
      if (current !== 'home') return;
      box.innerHTML = cards(list) || '<div class="note">Keine Videos erhalten.</div>';
    }).catch(e => { if (current === 'home') problem(box, 'Trends lassen sich gerade nicht laden.<br><small>' + esc(e.message || e) + '</small>', home); });
  }

  function search() {
    view.className = '';
    view.innerHTML = '<form class="searchbar"><input type="search" placeholder="YouTube durchsuchen" autocomplete="off"><button>Suchen</button></form><div id="list"></div>';
    const input = view.querySelector('input'), box = view.querySelector('#list');
    view.querySelector('form').onsubmit = e => {
      e.preventDefault();
      const query = input.value.trim();
      if (!query) return;
      input.blur();
      box.innerHTML = '<div class="note"><div class="spin" style="margin:0 auto"></div></div>';
      Motor.call('search', { query }).then(list => {
        box.innerHTML = cards(list) || '<div class="note">Nichts gefunden.</div>';
      }).catch(err => problem(box, 'Die Suche hat nicht geklappt.<br><small>' + esc(err.message || err) + '</small>', () => view.querySelector('form').requestSubmit()));
    };
    input.focus();
  }

  function route() {
    const tab = (location.hash || '#home').slice(1) || 'home';
    if (tab === 'classic') { Motor.call('classic'); history.replaceState(null, '', '#' + (current || 'home')); return; }
    if (tab === current) return;
    if (current === 'shorts') Shorts.close();
    current = tab;
    document.querySelectorAll('#nav a').forEach(a => a.classList.toggle('on', a.dataset.tab === tab));
    if (tab === 'shorts') Shorts.open(view);
    else if (tab === 'search') search();
    else { current = 'home'; home(); }
  }

  window.addEventListener('hashchange', route);
  window.addEventListener('error', e => console.error(e.message + ' @' + (e.filename || '').split('/').pop() + ':' + e.lineno));
  window.addEventListener('unhandledrejection', e => console.error('Promise: ' + (e.reason && e.reason.message || e.reason)));
  Motor.call('ready').catch(() => {});
  route();
  return { toast };
})();
