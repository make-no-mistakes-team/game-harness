export const bedWarsViewHtml = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>GameHarness · BedWars</title><link rel="stylesheet" href="/view.css"></head>
<body><header><div><h1>BedWars</h1><p id="match-status" role="status">Connecting to match…</p></div>
<nav><button id="overview" hidden>All players</button><button id="start" hidden>Start match</button><button id="stop" class="danger" disabled>Stop match</button></nav></header>
<p id="error" role="alert" hidden></p><main id="players" aria-label="Player perspectives"></main>
<footer><span id="match-id"></span><span id="result"></span></footer>
<script src="/view.js"></script></body></html>`;

export const bedWarsViewCss = `
:root { color-scheme: dark; font-family: system-ui, sans-serif; background: #10151a; color: #e9f0f5 }
* { box-sizing: border-box } body { margin: 0; min-height: 100vh }
header { display: flex; align-items: center; justify-content: space-between; gap: 20px; padding: 20px 28px; border-bottom: 1px solid #33414c }
h1 { font-size: 23px; margin: 0 0 5px } p { margin: 0; color: #afbdc7 }
nav { display: flex; gap: 10px; flex-wrap: wrap }
button, select { font: inherit; color: inherit; background: #23313c; border: 1px solid #4a606f; border-radius: 5px; padding: 9px 13px }
button { cursor: pointer } button:hover { background: #304653 } button:disabled { cursor: default; opacity: .5 }
button:focus-visible, select:focus-visible { outline: 3px solid #73d9da; outline-offset: 3px }
.danger { border-color: #ab6666; color: #ffc5c5 }
#error { margin: 16px 28px; padding: 12px; border: 1px solid #bd7676; color: #ffcece; background: #321d24 }
#players { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 16px; padding: 20px 28px }
.player { min-width: 0; border: 1px solid #344550; border-top: 4px solid var(--team-color,#829cae); border-radius: 6px; overflow: hidden; background: #162028 }
.player header { padding: 12px 14px; align-items: flex-start; border: 0 }
.player h2 { font-size: 17px; margin: 0 0 4px }
.identity { color: #b4c3ce; font-size: 13px; overflow-wrap: anywhere }
.state { font-size: 13px; color: #a9d8d4; text-align: right; max-width: 45% }
.view { width: 100%; position: relative; aspect-ratio: 16/9; padding: 0; display: block; border: 0; border-radius: 0; background: #0a0e12; overflow: hidden }
.view img { display: block; width: 100%; height: 100%; object-fit: contain }
.empty { position: absolute; inset: 0; display: grid; place-items: center; color: #9aabb9 }
.details { display: flex; align-items: center; justify-content: space-between; padding: 10px 14px; gap: 12px; min-height: 45px; font-size: 13px }
.freshness { color: #9eb0bc } .stale .freshness { color: #f0c67c }
.model-label { display: flex; align-items: center; gap: 10px; width: 100%; margin: 0 }
.model-label select { flex: 1; min-width: 0; font-size: 13px; padding: 7px }
.focused { grid-template-columns: 1fr!important } .focused .player:not(.selected) { display: none }
footer { display: flex; justify-content: space-between; gap: 15px; padding: 0 28px 20px; color: #8fa5b4; font-size: 12px; overflow-wrap: anywhere }
[hidden] { display: none!important }
@media (min-width:801px) and (min-height:550px) {
  body { display: flex; flex-direction: column; height: 100dvh }
  body > header, footer { flex: none }
  #players { flex: 1; min-height: 0; overflow: auto; grid-auto-rows: minmax(140px, 1fr) }
  .player { display: flex; flex-direction: column }
  .player header, .details { flex: none }
  .view { flex: 1; min-height: 0; aspect-ratio: auto }
}
@media(max-width:800px) { header { padding: 16px; align-items: flex-start } #players { padding: 16px; grid-template-columns: 1fr } .player header { padding: 12px } footer { padding: 0 16px 16px } }
`;

export const bedWarsViewJs = String.raw`
const players = document.getElementById('players');
const status = document.getElementById('match-status');
const error = document.getElementById('error');
const start = document.getElementById('start');
const stop = document.getElementById('stop');
const overview = document.getElementById('overview');
const cards = new Map();
let csrf = null, models = [], focus = null, match = null, closed = false, starting = false, stopping = false;
let commandError = '';
function showError(message) { error.textContent = message; error.hidden = !message; }
function node(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text) element.textContent = text;
  return element;
}
function selectPlayer(id) {
  focus = id;
  players.classList.toggle('focused', id !== null);
  overview.hidden = id === null;
  for (const [key, card] of cards) card.article.classList.toggle('selected', key === id);
}
overview.addEventListener('click', () => selectPlayer(null));
async function request(path, body, signal) {
  const response = await fetch(path, {
    method: body === undefined ? 'GET' : 'POST', credentials: 'same-origin', cache: 'no-store', signal,
    headers: body === undefined ? {} : { 'content-type': 'application/json', 'x-csrf-token': csrf },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    const failure = await response.json().catch(() => ({}));
    throw new Error(failure.error || 'Match request failed');
  }
  return response;
}
function disposeCard(card) {
  card.controller?.abort();
  if (card.url) URL.revokeObjectURL(card.url);
  card.article.remove();
}
function makeCard(slot) {
  const article = node('section', 'player');
  const head = node('header'), identity = node('div');
  const title = node('h2'), model = node('p', 'identity'), state = node('p', 'state');
  identity.append(title, model);
  head.append(identity, state);
  const view = node('button', 'view');
  view.type = 'button';
  view.setAttribute('aria-label', 'Focus ' + slot.name + ' perspective');
  const image = node('img');
  image.alt = 'Game view for ' + slot.name;
  image.hidden = true;
  const empty = node('span', 'empty', 'Waiting for video');
  view.append(image, empty);
  view.addEventListener('click', () => selectPlayer(focus === slot.id ? null : slot.id));
  const details = node('div', 'details'), freshness = node('span', 'freshness', 'No frame received');
  details.append(freshness);
  const label = node('label', 'model-label', 'Model'), select = node('select');
  select.setAttribute('aria-label', 'Model for ' + slot.name);
  const placeholder = node('option', '', 'Choose model');
  placeholder.value = ''; placeholder.disabled = true;
  select.append(placeholder);
  for (const choice of models) {
    const option = node('option', '', choice.name);
    option.value = choice.id;
    select.append(option);
  }
  label.append(select); details.append(label); article.append(head, view, details); players.append(article);
  const card = { article, title, model, state, image, empty, freshness, label, select,
    frameAt: null, url: null, loading: false, controller: null, modelId: null };
  cards.set(slot.id, card);
  return card;
}
function render(value) {
  if (match !== null && match !== value.matchId) {
    for (const card of cards.values()) disposeCard(card);
    cards.clear(); selectPlayer(null);
  }
  match = value.matchId;
  status.textContent = value.totalRequests ? value.status + ' · ' + value.totalRequests + ' model requests' : value.status;
  document.getElementById('match-id').textContent = value.matchId ? 'Match ' + value.matchId : '';
  document.getElementById('result').textContent = value.winner ? 'Winner · ' + value.winner : '';
  const ids = new Set(value.slots.map(slot => slot.id));
  for (const [id, card] of cards) {
    if (ids.has(id)) continue;
    disposeCard(card); cards.delete(id);
    if (focus === id) selectPlayer(null);
  }
  for (const slot of value.slots) {
    const card = cards.get(slot.id) || makeCard(slot);
    card.title.textContent = slot.name;
    card.model.textContent = slot.team + ' · ' + (slot.modelId || 'Choose a model');
    card.state.textContent = [slot.life, slot.status, slot.usage && slot.usage.requests + ' requests'].filter(Boolean).join(' · ');
    card.article.style.setProperty('--team-color', /^#[0-9a-f]{6}$/i.test(slot.color) ? slot.color : '#829cae');
    if (card.modelId !== slot.modelId) {
      card.select.value = slot.modelId || ''; card.modelId = slot.modelId;
    }
    card.label.hidden = !value.configurable;
    card.freshness.hidden = value.configurable;
    card.select.disabled = starting || stopping;
  }
  start.hidden = !value.configurable;
  start.disabled = starting || stopping || value.slots.length !== 4 || models.length === 0;
  stop.disabled = stopping || value.configurable;
  players.style.gridTemplateColumns = value.slots.length === 1 ? '1fr' : '';
}
async function updateFrame(id, card) {
  if (card.loading || closed || document.hidden) return;
  card.loading = true;
  const controller = new AbortController(); card.controller = controller;
  const timer = setTimeout(() => controller.abort(), 4000);
  try {
    const response = await request('/api/frame/' + encodeURIComponent(id), undefined, controller.signal);
    if (response.status === 204) return;
    const frameAt = Number(response.headers.get('x-frame-at'));
    const blob = await response.blob();
    if (closed || cards.get(id) !== card) return;
    const url = URL.createObjectURL(blob), old = card.url;
    card.url = url; card.image.src = url; card.image.hidden = false; card.empty.hidden = true;
    card.frameAt = Number.isFinite(frameAt) && frameAt > 0 ? frameAt : null;
    if (old) URL.revokeObjectURL(old);
  } catch {
    if (!card.url) card.empty.textContent = 'Video unavailable';
  } finally {
    clearTimeout(timer); card.loading = false; card.controller = null;
  }
}
async function poll() {
  if (closed) return;
  try {
    const response = await request('/api/state', undefined, AbortSignal.timeout(5000));
    render(await response.json()); showError(commandError);
  } catch (failure) {
    showError(failure.message); status.textContent = 'Connection unavailable · displayed state may be stale';
  } finally { if (!closed) setTimeout(poll, 1000); }
}
async function command(path, body) {
  const isStop = path === '/api/stop';
  if (isStop) { stopping = true; stop.disabled = true; }
  else starting = true;
  start.disabled = true;
  for (const card of cards.values()) card.select.disabled = true;
  commandError = ''; showError('');
  try { await request(path, body, AbortSignal.timeout(15000)); }
  catch (failure) { commandError = failure.message; showError(commandError); }
  finally { if (isStop) stopping = false; else starting = false; }
}
start.addEventListener('click', () => command('/api/start', {
  selections: [...cards].map(([slotId, card]) => ({ slotId, modelId: card.select.value })),
}));
stop.addEventListener('click', () => command('/api/stop', {}));
const frameTimer = setInterval(() => {
  for (const [id, card] of cards) {
    const age = card.frameAt === null ? null : Math.max(0, Date.now() - card.frameAt);
    card.article.classList.toggle('stale', age === null || age > 3000);
    card.freshness.textContent = age === null ? 'No frame received' : age > 3000 ? 'Last frame ' + Math.floor(age / 1000) + 's ago' : 'Live';
    void updateFrame(id, card);
  }
}, 500);
addEventListener('pagehide', () => {
  closed = true; clearInterval(frameTimer);
  for (const card of cards.values()) disposeCard(card);
});
(async () => {
  try {
    const token = new URLSearchParams(location.hash.slice(1)).get('token');
    history.replaceState(null, '', location.pathname);
    const response = await fetch('/api/session', {
      method: 'POST', credentials: 'same-origin', headers: token ? { authorization: 'Bearer ' + token } : {},
    });
    if (!response.ok) throw new Error('Open the private viewer link printed by the match runner.');
    const session = await response.json(); csrf = session.csrf; models = session.models;
    await poll();
  } catch (failure) { showError(failure.message); }
})();
`;
