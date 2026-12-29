// Shorts: endloser Feed, ein Video je Bildschirm, hoch und runter wischen.
const Shorts = (() => {
  let reel, items = [], token = null, loadingFeed = false, ended = false;
  let active = -1, muted = false, observer = null;
  const players = new Map();          // Index -> Player
  const KEEP = 1;                     // so viele Nachbarn bleiben geladen

  const probe = document.createElement('video');
  const audioProbe = document.createElement('audio');

  function mime(s, kind) {
    const base = (s.format === 'webm' ? kind + '/webm' : kind + '/mp4');
    return s.codec ? base + '; codecs="' + s.codec + '"' : base;
  }
  const side = s => Math.min(s.width || s.height || 0, s.height || s.width || 0);

  // Welche Streams nimmt die Seite? Am liebsten eine Datei mit Bild und Ton, sonst HLS,
  // sonst Bild und Ton getrennt und im Gleichlauf.
  function choose(info) {
    const out = [];
    const muxed = (info.muxed || []).filter(s => probe.canPlayType(mime(s, 'video')) !== '')
      .sort((a, b) => side(b) - side(a));
    const hlsOk = info.hls && probe.canPlayType('application/vnd.apple.mpegurl') !== '';
    const vids = (info.video || []).filter(s => probe.canPlayType(mime(s, 'video')) !== '');
    const upTo = vids.filter(s => side(s) <= 720).sort((a, b) => side(b) - side(a));
    const rest = vids.filter(s => side(s) > 720).sort((a, b) => side(a) - side(b));
    const video = upTo.concat(rest);
    const auds = (info.audio || []).filter(s => audioProbe.canPlayType(mime(s, 'audio')) !== '')
      .sort((a, b) => (b.format === 'm4a') - (a.format === 'm4a') || (b.bitrate || 0) - (a.bitrate || 0));
    // H.264 zuerst: das spielt jedes Handy ohne Mühe
    video.sort((a, b) => ((b.codec || '').startsWith('avc') && side(b) <= 720) - ((a.codec || '').startsWith('avc') && side(a) <= 720));
    if (video.length && auds.length) out.push({ kind: 'getrennt', video: video[0].url, audio: auds[0].url, q: side(video[0]) });
    if (muxed.length) out.push({ kind: 'eine Datei', video: muxed[0].url, q: side(muxed[0]) });
    if (hlsOk) out.push({ kind: 'HLS', video: info.hls });
    if (video.length > 1 && auds.length) out.push({ kind: 'getrennt', video: video[1].url, audio: auds[0].url, q: side(video[1]) });
    // Eine einzelne Datei in guter Auflösung ist die einfachste Lösung: dann zuerst
    out.sort((a, b) => (b.kind === 'eine Datei' && (b.q || 0) >= 480) - (a.kind === 'eine Datei' && (a.q || 0) >= 480));
    return out;
  }

  function Player(index) {
    const item = items[index];
    const slide = reel.children[index];
    const p = { index, video: null, audio: null, info: null, variants: [], variant: -1, dead: false, reported: false, healed: false };
    const state = slide.querySelector('.state');
    const bar = slide.querySelector('.bar');

    function show(html) { state.innerHTML = html; }

    // Mitschreiben, ob die Selbstheilung (anderer Weg für dieses Video) geholfen hat
    function healResult(ok) {
      if (p.healLogged) return;
      p.healLogged = true;
      Motor.call('event', { type: 'heal', data: { video: item.id, before: p.healFrom || '', after: p.healTo || '', ok: ok } }).catch(() => {});
    }
    function fail(message) {
      if (p.dead) return;
      if (!p.reported) { p.reported = true; Motor.call('played', { id: item.id, ok: false, message: message }).catch(() => {}); }
      release();
      // Erster Fehlschlag: das Video über einen anderen Weg neu holen, bevor aufgegeben wird
      if (!p.healed && p.info) {
        p.healed = true;
        p.healFrom = p.info.route || '';
        show('<div class="spin"></div>');
        Motor.call('module', { name: 'heal', args: [item.id, p.info.route || '', 2004, 'WEB_SCREEN'] })
          .catch(() => null)
          .then(() => Motor.call('streams', { url: item.url }))
          .then(info => {
            if (p.dead) return;
            p.healTo = info.route || '';
            p.info = info; p.variants = choose(info); p.variant = -1; p.lastError = null; p.reported = false;
            start();
          })
          .catch(e => giveUp(String(e.message || e)));
        return;
      }
      giveUp(message);
    }

    function giveUp(message) {
      if (p.dead) return;
      if (p.healFrom !== undefined) healResult(false);
      show('<div>Lässt sich hier nicht abspielen.</div><button>Im Player öffnen</button><small style="opacity:.6">' + esc(message) + '</small>');
      state.querySelector('button').onclick = () => Motor.call('open', { url: item.url });
    }

    function release() {
      for (const el of [p.video, p.audio]) {
        if (el) { try { el.pause(); el.removeAttribute('src'); el.load(); el.remove(); } catch (e) {} }
      }
      p.video = p.audio = null;
    }

    function start() {
      p.variant++;
      release();
      const v = p.variants[p.variant];
      if (!v) return fail(p.lastError || 'kein passendes Format');
      const video = document.createElement('video');
      video.playsInline = true; video.loop = true; video.preload = 'auto'; video.muted = muted || !!v.audio;
      video.src = v.video;
      slide.insertBefore(video, slide.firstChild);
      p.video = video;
      let audio = null;
      if (v.audio) {
        audio = new Audio(); audio.preload = 'auto'; audio.src = v.audio; audio.muted = muted; audio.loop = true;
        p.audio = audio;
        const sync = () => { if (Math.abs(audio.currentTime - video.currentTime) > 0.3) audio.currentTime = video.currentTime; };
        video.addEventListener('playing', () => { sync(); if (active === index) audio.play().catch(() => {}); });
        video.addEventListener('pause', () => audio.pause());
        video.addEventListener('waiting', () => audio.pause());
        video.addEventListener('seeked', sync);
        video.addEventListener('timeupdate', sync);
        audio.addEventListener('error', () => { p.lastError = 'Ton: ' + mediaError(audio); if (p.audio === audio) start(); });
      }
      video.addEventListener('playing', () => {
        show('');
      });
      // "Spielt ab" zählt erst am Ende des Videos oder nach einer Minute: manche Adressen
      // beginnen gut und werden erst später abgewiesen
      video.addEventListener('timeupdate', () => {
        if (p.reported) return;
        if (video.currentTime >= 60 || (video.duration && video.currentTime >= video.duration - 0.7)) {
          p.reported = true;
          Motor.call('played', { id: item.id, ok: true, kind: v.kind }).catch(() => {});
          if (p.healFrom !== undefined) healResult(true);
        }
      });
      video.addEventListener('waiting', () => { if (active === index) show('<div class="spin"></div>'); });
      video.addEventListener('timeupdate', () => { if (video.duration) bar.style.width = (100 * video.currentTime / video.duration) + '%'; });
      video.addEventListener('error', () => { p.lastError = 'Bild (' + v.kind + '): ' + mediaError(video); if (p.video === video) start(); });
      if (active === index) play();
    }

    function play() {
      if (!p.video) return;
      const done = p.video.play();
      if (done && done.catch) done.catch(e => {
        // Ohne Ton darf jede Seite starten: lieber stumm als gar nicht
        if (e && e.name === 'NotAllowedError' && !p.video.muted) { muted = true; applyMute(); p.video.play().catch(() => {}); }
      });
    }

    p.play = () => { if (p.video && p.video.paused) play(); };
    p.pause = () => { if (p.video) p.video.pause(); if (p.audio) p.audio.pause(); };
    p.toggle = () => { if (!p.video) return; if (p.video.paused) play(); else p.pause(); };
    p.mute = () => { if (p.audio) { p.audio.muted = muted; p.video.muted = true; } else if (p.video) p.video.muted = muted; };
    p.destroy = () => { p.dead = true; release(); show(''); bar.style.width = '0'; };

    show('<div class="spin"></div>');
    Motor.call('streams', { url: item.url }).then(info => {
      if (p.dead) return;
      p.info = info;
      slide.querySelector('.u').textContent = info.uploader ? '@' + info.uploader : '';
      slide.querySelector('.t').textContent = info.title || '';
      slide.querySelector('.likes').textContent = count(info.likes);
      if (info.thumbnail) slide.style.backgroundImage = 'url("' + info.thumbnail + '")';
      p.variants = choose(info);
      start();
    }).catch(e => fail(String(e.message || e)));
    return p;
  }

  function mediaError(el) {
    const e = el.error;
    return e ? 'Fehler ' + e.code + (e.message ? ' ' + e.message : '') : 'unbekannt';
  }
  function esc(s) { return String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c])); }
  function count(n) {
    if (n == null || n < 0) return '';
    if (n >= 1e6) return (n / 1e6).toFixed(1).replace('.0', '') + ' Mio.';
    if (n >= 1e3) return (n / 1e3).toFixed(n >= 1e4 ? 0 : 1).replace('.0', '') + ' Tsd.';
    return String(n);
  }
  function applyMute() {
    players.forEach(p => p.mute());
    reel.querySelectorAll('.mute').forEach(b => b.textContent = muted ? 'Ton an' : 'Ton aus');
    Motor.call('put', { key: 'shorts.muted', value: muted ? '1' : '0' }).catch(() => {});
  }

  function addSlides(list) {
    for (const item of list) {
      if (items.some(x => x.id === item.id)) continue;
      const index = items.push(item) - 1;
      const slide = document.createElement('section');
      slide.className = 'slide';
      slide.dataset.index = index;
      slide.innerHTML = '<div class="shade"></div><div class="state"></div>' +
        '<div class="info"><div class="u"></div><div class="t"></div></div>' +
        '<div class="side"><div><button class="like">♥</button><small class="likes"></small></div>' +
        '<button class="mute">' + (muted ? 'Ton an' : 'Ton aus') + '</button>' +
        '<button class="open">Im Player</button></div><div class="bar"></div>';
      slide.addEventListener('click', e => {
        if (e.target.closest('.mute')) { muted = !muted; applyMute(); return; }
        if (e.target.closest('.open')) { const p = players.get(index); if (p) p.pause(); Motor.call('open', { url: item.url }); return; }
        if (e.target.closest('button')) return;
        const p = players.get(index); if (p) p.toggle();
      });
      reel.appendChild(slide);
      observer.observe(slide);
    }
  }

  function loadFeed() {
    if (loadingFeed || ended) return;
    loadingFeed = true;
    Motor.call('shortsFeed', { token: token || '' }).then(feed => {
      loadingFeed = false;
      token = feed.token || null;
      if (!token) ended = true;
      const before = items.length;
      addSlides(feed.items || []);
      if (before === 0 && items.length === 0) note('YouTube hat keine Shorts geliefert.', true);
      if (active < 0 && items.length) activate(0);
    }).catch(e => {
      loadingFeed = false;
      if (!items.length) note('Shorts lassen sich gerade nicht laden.<br><small>' + esc(e.message || e) + '</small>', true);
      else App.toast('Weitere Shorts lassen sich gerade nicht laden.');
    });
  }

  function note(html, retry) {
    reel.innerHTML = '<div class="note" style="color:#ccc">' + html + (retry ? '<br><button>Noch einmal</button>' : '') + '</div>';
    const b = reel.querySelector('button');
    if (b) b.onclick = () => { reel.innerHTML = ''; ended = false; token = null; loadFeed(); };
  }

  function activate(index) {
    if (index === active || !items[index]) return;
    const previous = players.get(active);
    if (previous) previous.pause();
    active = index;
    for (let i = index; i <= Math.min(items.length - 1, index + KEEP); i++) {
      if (!players.has(i)) players.set(i, Player(i));
    }
    players.forEach((p, i) => { if (Math.abs(i - index) > KEEP) { p.destroy(); players.delete(i); } });
    const current = players.get(index);
    if (current) current.play();
    if (index >= items.length - 3) loadFeed();
  }

  function open(view) {
    view.className = 'shorts';
    view.innerHTML = '<div class="reel"></div>';
    reel = view.firstChild;
    items = []; token = null; ended = false; active = -1; players.clear();
    observer = new IntersectionObserver(entries => {
      for (const e of entries) {
        if (e.isIntersecting && e.intersectionRatio >= 0.6) activate(Number(e.target.dataset.index));
      }
    }, { root: reel, threshold: [0.6] });
    reel.innerHTML = '<div class="note"><div class="spin" style="margin:0 auto"></div></div>';
    Motor.call('get', { key: 'shorts.muted' }).then(v => { muted = v === '1'; }).catch(() => {})
      .then(() => { reel.innerHTML = ''; loadFeed(); });
  }

  function close() {
    players.forEach(p => p.destroy());
    players.clear();
    if (observer) observer.disconnect();
    active = -1;
  }

  // Seite im Hintergrund (App verlassen): nichts spielt weiter
  document.addEventListener('visibilitychange', () => {
    const p = players.get(active);
    if (!p) return;
    if (document.hidden) p.pause(); else p.play();
  });

  return { open, close };
})();
