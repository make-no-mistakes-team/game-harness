// All trace content is rendered via textContent or drawn to a canvas.
export function layout(fonts:string) {
  return `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; font-src data:; connect-src 'none'; base-uri 'none'; form-action 'none'">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>GameHarness · Decision replay</title>
<style>
${fonts}
:root{color-scheme:dark;--base:#1d2426;--panel:#262f31;--raised:#3b4749;--dim:#b3bdb7;--ink:#121819;--text:#f1e8d3;--gold:#f4b942;--teal:#4bb5a7;--warn:#ff8a7e;--gap:20px}
*{box-sizing:border-box}body{margin:0;color:var(--text);background:var(--base);font:600 16px/1.45 nunito,system-ui,sans-serif}
main{max-width:1632px;margin:auto;padding:0 24px 24px}header,.row,.tools,.legend,.time,.meta{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
header{height:auto;min-height:75px;border-bottom:1px solid var(--raised);gap:20px;margin-bottom:var(--gap);padding-block:10px}
h1,h2,h3,p{margin:0}h1{font-size:clamp(20px,2.1vw,30px);letter-spacing:-.03em}h2{font-size:20px}h3{font-size:15px;color:var(--dim)}h2,h3,button{font-weight:800}
mark{background:none;color:var(--gold)}.meta{margin-left:auto;font-size:14px;color:var(--dim)}.meta strong{color:var(--gold)}.muted,small{color:var(--dim)}
[data-bad=true],#verdict[data-bad=true],#error{color:var(--warn)}.num{font-family:pixelify-sans,monospace;font-size:21px;line-height:1.28}
button,select{font:800 15px nunito,system-ui,sans-serif;color:inherit;background:#33403f;
padding:8px 13px;border:2px solid var(--ink);border-radius:0;box-shadow:inset 0 2px var(--raised);cursor:pointer}
button:hover,select:hover{background:#465555}button:active{box-shadow:inset 0 2px var(--ink)}
button:disabled,select:disabled{opacity:.52;cursor:default}
button:focus-visible,select:focus-visible,input:focus-visible,summary:focus-visible,canvas:focus-visible{outline:3px solid var(--gold);outline-offset:3px}
#play{background:var(--gold);color:#2a1a00;box-shadow:inset 0 2px #ffda7c;min-width:76px}#play:hover{background:#ffcf6d}
.workspace{display:grid;grid-template-columns:minmax(0,1fr) clamp(315px,29vw,420px);gap:var(--gap);align-items:start}
section,aside{min-width:0}aside{background:var(--panel);border-top:2px solid var(--raised);padding:16px 18px;overflow-wrap:anywhere}
.row,.time{justify-content:space-between}.row{margin-bottom:10px}
.map{position:relative;background:var(--ink);border:2px solid #0e1415;box-shadow:inset 0 2px var(--raised)}
#world{display:block;width:100%;height:clamp(275px,45vh,610px);image-rendering:pixelated}
#hover{background:#151c1e;color:var(--dim);font-size:14px;padding:7px 10px;display:block}
.legend{gap:7px 16px;color:var(--dim);font-size:14px;margin:9px 0 17px}
.legend span:before{content:"";display:inline-block;width:10px;height:10px;background:var(--swatch);margin-right:6px;outline:1px solid #aeb8af55}
.timeline{background:#161c1e;padding:12px 14px;border:1px solid var(--ink)}
#strip{display:block;width:100%;height:22px;cursor:pointer}input[type=range]{width:100%;height:23px;margin:0;accent-color:var(--gold);cursor:pointer}
.time{margin-bottom:10px}.tools{gap:8px}.timeline .tools{margin-top:7px}.tools output{min-width:38px;text-align:center}
#events{flex:1 1 173px;min-width:0;max-width:100%}select{max-width:100%}
#why{background:#2c2822;box-shadow:inset 0 2px #4a4134;color:#d1c5af;padding:12px 14px;margin:12px 0}
#goal{margin-top:8px;font-size:18px}#method{color:var(--gold);font-size:21px}
.group{margin-top:14px;padding-top:14px;border-top:1px solid var(--raised)}.group p{margin-block:3px}
#effect{color:#8ad6cb}#hold{color:#ffdc91}#choices,#rejected{list-style:none;padding:0;margin:6px 0;max-height:238px;overflow:auto}
li{padding-block:6px}li+li{border-top:1px solid var(--raised)}li small{display:block;font-size:14px}
.rank{display:flex;justify-content:space-between;align-items:baseline;gap:10px}.rank b{color:#80d2c7;font-variant-numeric:tabular-nums}
#evidence{margin-top:var(--gap);border-top:2px solid var(--raised);padding-top:16px}
#evidence p{max-width:93ch;font-size:15px;color:var(--dim);margin-block:7px}
table{width:100%;text-align:right;font-size:15px;font-variant-numeric:tabular-nums;border-collapse:collapse;white-space:nowrap}
table :first-child{text-align:left}th,td{border-bottom:1px solid var(--raised);padding:7px 10px}th{color:var(--dim)}
.scroll{overflow:auto}#caution{color:var(--gold)}summary{cursor:pointer;margin-top:12px;font-weight:800}
@media(max-width:1120px){:root{--gap:14px}main{padding:0 15px 20px}.meta{margin-left:0}header{gap:5px 16px}}
@media(max-width:830px){.workspace{display:block}main{padding:0 12px 20px}.time{gap:6px}header{min-height:0}#world{height:clamp(230px,40vh,400px)}.tools{gap:5px}button,select{padding:7px 10px}.legend{margin-bottom:12px}}
@media(forced-colors:active){button,select{border:2px solid ButtonText}.map{border:2px solid CanvasText}}
</style></head>
<body><main>
<header><h1><mark>GameHarness</mark> · Decision replay</h1>
<div class="meta"><span>Private · Offline</span><strong id="verdict">Reading the trace…</strong></div></header>
<p id="error" role="alert"></p>
<div class="workspace">
<section aria-label="Recorded observations">
<div class="row"><h2>Observed terrain</h2>
<div class="tools">
<label>View <select id="projection"><option value="plan">Overhead</option><option value="iso">Isometric</option></select></label>
<label>Radius <select id="radius"><option>8</option><option selected>16</option><option>32</option></select></label>
<div class="tools"><button id="down" aria-label="Lower the map by one block">−</button><output id="layer">Y</output><button id="up" aria-label="Raise the map by one block">+</button>
<button id="reset" aria-label="Follow the player’s height">Follow</button></div></div></div>
<div class="map"><canvas id="world" aria-label="Terrain observed through the selected tick"></canvas>
<output id="hover">Move over the map to inspect a cell.</output></div>
<div class="legend"><span style="--swatch:#f4b942">Player and heading</span><span style="--swatch:#4bb5a7">Path so far</span>
<span style="--swatch:#f1e8d3">Target</span><span style="--swatch:#121819">Unmapped</span></div>
<div class="timeline">
<div class="time"><div class="tools"><button id="play">Play</button>
<button id="prev" aria-label="Previous tick">◀</button><button id="next" aria-label="Next tick">▶</button>
<output id="clock" class="num"></output></div><output id="frame"></output></div>
<canvas id="strip" aria-hidden="true"></canvas>
<input type="range" min="0" max="0" value="0" id="seek" aria-label="Current recorded tick">
<div class="tools"><label for="events">Jump to</label><select id="events"></select>
<button id="previousGap">Previous gap</button><button id="nextGap">Next gap</button></div>
<output id="interval" class="muted"></output></div>
<div class="legend"><span style="--swatch:#4bb5a7">Effect reported</span><span style="--swatch:#ff8a7e">Unconfirmed</span>
<span style="--swatch:#f4b942">Hold</span><span style="--swatch:#849399">Unknown</span></div>
</section>
<aside aria-label="Decision at selected tick">
<div class="row"><h2>Decision</h2><span id="revision" class="muted"></span></div>
<p id="goal"></p><h2 id="method"></h2><p id="why"></p>
<h3>Observed effect</h3><p id="effect"></p>
<div class="group"><h3>Hold evidence</h3><p id="hold"></p></div>
<div class="group"><h3>Physical input</h3><p id="input"></p><p id="position" class="muted"></p><p id="target" class="muted"></p><p id="vitals" class="muted"></p></div>
<div class="group"><h3 id="choicesTitle">Alternatives</h3><ol id="choices"></ol>
<h3>Rejected</h3><ul id="rejected"></ul></div>
</aside>
</div>
<section id="evidence">
<h2>Continuity review</h2>
<p id="coverage"></p><strong id="caution"></strong>
<div class="scroll"><table><thead><tr><th>Intervals</th><th>Count</th><th>Mean</th><th>p95</th><th>Longest</th><th>Total</th><th>Over 10 s</th></tr></thead><tbody id="metrics"></tbody></table></div>
<details><summary>How to read this evidence</summary>
<p>Area markers flag travel of at least ten blocks within five blocks of the same point for over ten seconds. These windows may include useful work or combat. Select an area to inspect movement even when the actor reports progress.</p>
<p>The map uses only witnessed cells at or before the selected tick. It shows the highest recorded non-air cell in a nine-block band ending at Y. Older terrain may have changed. The target marker can indicate a hypothesis. The trail is measured movement.</p>
<p>The audit covers the whole recorded timeline. Effects refer to the preceding interval. A hold is the player’s stated reason for the next interval. Check both against normal-speed footage. An owner, label or key change alone never ends an interval. Missing samples, changes of scope and clock gaps above 250 ms are unknown.</p>
<p>Inspect all unconfirmed stretches, including brief ones, and the continuous time without effects across holds. Review long holds, repeated motion, rapid corrections, safety and naturalness manually. The release target requires no unproductive gap over 10 seconds and mean at most 3 seconds. A missing end marker leaves the tail unverified.</p>
</details></section>
</main>`;
}
