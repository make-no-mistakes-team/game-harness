import type { Interval, Region, Summary, Tick } from "./review-evidence.ts";
import { PrefixMap, type ChunkInfo } from "./review-map.ts";

const $ = <T extends HTMLElement = HTMLElement>(id:string) => document.getElementById(id) as T;
const put = (id:string,value:string) => { $(id).textContent = value; };
const {chunks,spans,pockets,report} = JSON.parse($("index").textContent!) as {
  chunks:ChunkInfo[]; spans:Interval[]; pockets:Region[]; report:Summary;
};
const times = chunks.flatMap(chunk=>chunk.times);
const seek = $<HTMLInputElement>("seek");
const events = $<HTMLSelectElement>("events");
const world = $<HTMLCanvasElement>("world");
const strip = $<HTMLCanvasElement>("strip");
const region = new PrefixMap();
const last = times.length - 1;
let desired = 0, shown = -1, busy = false, playing = false, origin = 0;
let yOffset = 0;
const duration = (v:number|null)=>v === null ? "—" : (v/1000).toFixed(3)+" s";
function clock(ms:number) {
  return Math.floor(ms/60000)+":"+String(Math.floor(ms/1000)%60).padStart(2,"0")+"."+String(Math.floor(ms%1000)).padStart(3,"0");
}

function stats() {
  const caution:string[] = [];
  if (report.blocked) caution.push("Threshold exceeded.");
  if (report.dilution) caution.push("Check sensitivity to short gaps.");
  if (!report.closed) caution.push("Unsealed trace.");
  if (report.incomplete) caution.push("Evidence incomplete.");
  if (report.noEffect.overLimit) caution.push("More than 10 seconds without a recorded effect.");
  if (report.pocketChecks) caution.push("Check repeated movement in "+report.pocketChecks+" small areas.");
  put("verdict",(report.blocked ? "Timing flag" : report.incomplete ? "Incomplete" : "Recorded") + " · Human review required");
  $("verdict").dataset.bad = String(report.blocked || report.incomplete);
  put("caution",caution.join(" "));
  put("coverage",report.ticks.toLocaleString()+" ticks recorded over "+duration(report.elapsedMs)+". "+
    (report.fraction === null ? "No time measured." : (100*report.fraction).toFixed(2)+"% unconfirmed.")+
    " Review footage before judging continuity and movement.");
  function add(name:string,d:Summary["stalls"]) {
    const row = $<HTMLTableSectionElement>("metrics").insertRow();
    for (const cell of [name,d.count,duration(d.meanMs),duration(d.p95Ms),duration(d.maxMs),duration(d.totalMs),d.overLimit])
      row.insertCell().textContent = String(cell);
    row.dataset.bad = String(d.overLimit>0 || (d.meanMs ?? 0)>3000);
  }
  add("All unconfirmed",report.stalls);
  add("At least 0.5 s",report.halfSecond);
  add("At least 1 s",report.oneSecond);
  add("Holds",report.holds);
  add("Without effects, including holds",report.noEffect);
  add("Unknown",report.unknown);
}

// upperBound returns the last matching entry even for equal wall stamps.
function atOrBefore<T>(array:T[], value:number, key:(v:T)=>number) {
  let lo=0, hi=array.length;
  while (lo<hi) {
    const mid=Math.floor((lo+hi)/2);
    if (key(array[mid]!)<=value) lo=mid+1;
    else hi=mid;
  }
  return Math.max(0,lo-1);
}
const timeIndex = (ms:number) => atOrBefore(times,ms,x=>x);
const cache = new Map<number,Tick[]>();
async function batch(index:number) {
  const n = atOrBefore(chunks,index,chunk=>chunk.start);
  const info = chunks[n]!;
  let rows = cache.get(n);
  if (!rows) {
    const binary = atob($("part"+n).textContent!);
    const bytes = Uint8Array.from(binary,s=>s.charCodeAt(0));
    const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream("gzip"));
    rows = await new Response(stream).json() as Tick[];
    if (cache.size >= 4) cache.delete(cache.keys().next().value!);
    cache.set(n,rows);
  }
  return {rows, start:info.start};
}

function canvas(el:HTMLCanvasElement) {
  const w = el.clientWidth, h = el.clientHeight;
  const scale = window.devicePixelRatio || 1;
  el.width = Math.round(w*scale);
  el.height = Math.round(h*scale);
  const ctx=el.getContext("2d")!;
  ctx.scale(scale,scale);
  return {ctx,w,h};
}
const colors = {effect:"#4bb5a7",unconfirmed:"#ff8a7e",hold:"#f4b942",unknown:"#849399"};
const labels = {effect:"Effect",unconfirmed:"Gap",hold:"Hold",unknown:"Unknown"};
const marks = spans.filter(s=>s.kind!=="effect");
const gaps = marks.filter(s=>s.kind==="unconfirmed");
function timeline(index:number) {
  const {ctx,w,h} = canvas(strip);
  const k=w/Math.max(1,report.elapsedMs);
  for (const s of spans) {
    ctx.fillStyle=colors[s.kind];
    ctx.fillRect(s.start*k,0,Math.max((s.end-s.start)*k,1),h);
  }
  const pos = times[index]!*k;
  ctx.fillStyle="#121819"; ctx.fillRect(pos-3,0,6,h);
  ctx.fillStyle="#f1e8d3"; ctx.fillRect(pos-1,0,2,h);
}

type Dot = {x:number;y:number;z:number};
const trail:Dot[] = [];
const coords = (p:Dot) => [p.x,p.y,p.z].map(x=>x.toFixed(1)).join(" / ");
function inspect(row:Tick, index:number) {
  const span = spans[atOrBefore(spans,row.ms,s=>s.start)];
  put("interval",span && span.start<=row.ms && row.ms<span.end
    ? "Timeline · "+labels[span.kind]+" from "+clock(span.start)+" to "+clock(span.end)+" ("+duration(span.end-span.start)+")"
    : "End of recorded samples");
  put("frame","Tick "+row.tick+" · Visit "+row.visit+" · Life "+row.life);
  put("clock",clock(row.ms)+" / "+clock(report.elapsedMs));
  put("goal",row.goal || "Goal pending");
  put("method",row.method || "No method");
  put("why",row.reason || "No reason recorded");
  put("revision","Revision "+row.revision);
  put("effect",row.effect || "None recorded");
  put("hold",row.hold || "None recorded");
  put("position",row.dimension+" · "+coords(row)+" · Yaw "+row.yaw.toFixed(1)+"° · Pitch "+row.pitch.toFixed(1)+"°");
  put("target",row.target ? "Target "+coords(row.target) : "No recorded target");
  put("vitals",row.health==null || row.food==null ? "" : row.health.toFixed(1)+" HP · "+row.food+" food");
  const input = row.inputs;
  put("input",input ? [input.forward && "Forward "+input.forward,input.right && "Right "+input.right,
    input.jump && "Jump",input.sprint && "Sprint",input.sneak && "Sneak",input.action,input.result].filter(Boolean).join(" · ") || "Released"
    : "Unknown");
  put("choicesTitle","Alternatives · "+row.choices.length);
  const list = $("choices");
  list.replaceChildren();
  for (const c of [...row.choices].sort((a,b)=>b.score-a.score)) {
    const li = document.createElement("li"), group = document.createElement("div");
    group.className="rank";
    group.append(c.id);
    const score = document.createElement("b");
    score.textContent = c.score.toString();
    group.append(score);
    const why = document.createElement("small");
    why.textContent=c.reason;
    li.append(group,why); list.append(li);
  }
  if (!row.choices.length) list.textContent="No choices recorded";
  const rejects = $("rejected");
  rejects.replaceChildren();
  for (const s of row.rejected) {
    const li = document.createElement("li");
    li.textContent=s;
    rejects.append(li);
  }
  if (!row.rejected.length) rejects.textContent="None recorded";
  seek.value = String(index);
  seek.setAttribute("aria-valuetext","Tick "+row.tick+" at "+clock(row.ms));
  ($<HTMLButtonElement>("prev")).disabled = index === 0;
  ($<HTMLButtonElement>("next")).disabled = index === last;
  $<HTMLButtonElement>("previousGap").disabled = !gaps.length || gaps[0]!.index >= index;
  $<HTMLButtonElement>("nextGap").disabled = !gaps.length || gaps.at(-1)!.index <= index;
  events.value="";
  timeline(index);
}

function terrain(row:Tick,index:number) {
  const {ctx,w,h}=canvas(world);
  const radius=Number($<HTMLSelectElement>("radius").value);
  const iso=$<HTMLSelectElement>("projection").value === "iso";
  const x=Math.floor(row.x), y=Math.floor(row.y)+yOffset, z=Math.floor(row.z);
  put("layer","Y "+y);
  put("hover","Move over a cell to inspect it. Cut plane Y "+y+" to "+(y-8)+".");
  const scale = iso ? Math.min((w-26)/(4*radius+2),(h-52)/(2*radius+9)) : (Math.min(w,h)-26)/(2*radius+1);
  function map(px:number,py:number,pz:number) {
    const dx=px-x-.5, dz=pz-z-.5;
    return iso ? [w/2+scale*(dx-dz),h/2+scale*((dx+dz)/2+(y-py-3)*.65)] as const
      : [w/2+scale*dx,h/2+scale*dz] as const;
  }
  function polygon(a:number,b:number) {
    ctx.beginPath();
    if (iso) {
      ctx.moveTo(a-scale,b); ctx.lineTo(a,b-scale/2); ctx.lineTo(a+scale,b); ctx.lineTo(a,b+scale/2); ctx.closePath();
    } else ctx.rect(a-scale/2,b-scale/2,scale,scale);
  }
  const pixels:{a:number;b:number;label:string}[]=[];
  ctx.lineWidth=.6; ctx.strokeStyle="#253033";
  for (let dx=-radius;dx<=radius;dx++) for (let dz=-radius;dz<=radius;dz++) {
    polygon(...map(x+dx+.5,y,z+dz+.5));ctx.stroke();
  }
  const blocks=region.slice(x,y,z,radius);
  blocks.sort((a,b)=>a.x+a.z-b.x-b.z);
  for (const cell of blocks) {
    const [a,b]=map(cell.x+.5,cell.y,cell.z+.5);
    ctx.fillStyle = /(?:fire|lava|magma)/.test(cell.id) ? "#c26342" : cell.id.includes("water") ? "#47769e" :
      /grass|leaves|log/.test(cell.id) ? "#588663" : /ore/.test(cell.id) ? "#9abac1" :
      cell.id.startsWith("contact_") ? "#394442" : /nether|soul|brick/.test(cell.id) ? "#825848" : "#6b7778";
    ctx.globalAlpha = cell.index === index ? 1 : .86-(y-cell.y)*.04;
    polygon(a,b);ctx.fill();ctx.stroke();
    pixels.push({a,b,label:cell.id+" · "+coords(cell)+" · mapped at "+clock(times[cell.index]!)});
  }
  ctx.globalAlpha=1;
  world.onpointermove = event => {
    const rect=world.getBoundingClientRect();
    let label="Unmapped here";
    for (let i=pixels.length-1;i>=0;i--) {
      const p=pixels[i]!;
      const dx=Math.abs(event.clientX-rect.left-p.a), dz=Math.abs(event.clientY-rect.top-p.b);
      if (iso ? dx+2*dz<=scale : Math.max(dx,dz)<=scale/2) { label=p.label;break; }
    }
    put("hover",label);
  };
  ctx.lineWidth=2.8;ctx.strokeStyle="#4bb5a7";ctx.beginPath();
  let active=false;
  for (const p of trail) {
    if (Math.abs(p.x-x-.5)>radius || Math.abs(p.z-z-.5)>radius || p.y>y+1 || p.y<y-8) {active=false;continue;}
    const pos = map(p.x,p.y-1,p.z);
    if (active) ctx.lineTo(...pos); else ctx.moveTo(...pos);
    active=true;
  }
  ctx.stroke();
  const t=row.target;
  if (t && Math.abs(t.x-x-.5)<=radius && Math.abs(t.z-z-.5)<=radius && t.y<=y+1 && t.y>=y-8) {
    const [u,v]=map(t.x,t.y-1,t.z);
    ctx.strokeStyle="#f1e8d3";ctx.strokeRect(u-6,v-6,12,12);
  }
  const [a,b]=map(row.x,row.y-1,row.z);
  const rad=row.yaw*Math.PI/180;
  const [ta,tb]=map(row.x-Math.sin(rad),row.y-1,row.z+Math.cos(rad));
  ctx.save();ctx.translate(a,b);ctx.rotate(Math.atan2(tb-b,ta-a));
  ctx.fillStyle="#f4b942";ctx.strokeStyle="#121819";ctx.lineWidth=1.6;
  ctx.beginPath();ctx.moveTo(13,0);ctx.lineTo(-8,-8);ctx.lineTo(-3,0);ctx.lineTo(-8,8);ctx.closePath();
  ctx.fill();ctx.stroke();ctx.restore();
  ctx.fillStyle="#b3bdb7";ctx.font="14px nunito, sans-serif";
  ctx.fillText((iso ? "↗ N" : "↑ N")+"   ·   "+blocks.length+" mapped columns",12,22);
}

let rendered:Tick | undefined;
async function render() {
  if (busy) return;
  busy=true;
  try {
    while (desired !== shown) {
      const index = desired;
      const data = await batch(index);
      const row = data.rows[index-data.start]!;
      const start = region.begin(row.dimension,index,row);
      if (start === 0) trail.length=0;
      let previous=rendered;
      for (let cursor=start;cursor<=index;) {
        // Extents are a seek index only. The actual map sees only records
        // at or before the requested frame. Keep the recent trail intact.
        const info=chunks[atOrBefore(chunks,cursor,c=>c.start)]!;
        const end=info.start+info.times.length;
        if (end<index-200 && !region.intersects(info.bounds)) {
          cursor=end;
          continue;
        }
        const part = await batch(cursor);
        for (;cursor<=index && cursor<part.start+part.rows.length;cursor++) {
          const t = part.rows[cursor-part.start]!;
          region.advance(row.dimension,index,cursor,t);
          if (!previous || previous.life!==t.life || previous.visit!==t.visit || previous.dimension!==t.dimension ||
              previous.tick+1!==t.tick || t.ms-previous.ms>250) trail.length=0;
          if (cursor>=index-200) trail.push({x:t.x,y:t.y,z:t.z});
          previous=t;
        }
      }
      if (trail.length>201) trail.splice(0,trail.length-201);
      shown=index; rendered=row;
      if (index!==desired) continue;
      inspect(row,index); terrain(row,index);
    }
  } catch {
    pause();
    put("error","Unable to read the replay. Open this intact file in a current browser with gzip support.");
  } finally { busy=false; }
}

function pause() {
  playing=false;
  put("play","Play");
}
function jump(index:number) {
  pause();
  desired=Math.max(0,Math.min(last,index));
  void render();
}
function animate() {
  if (!playing) return;
  const ms=performance.now()-origin;
  desired=timeIndex(ms);
  void render();
  if (desired===last) pause();else requestAnimationFrame(animate);
}
$("play").onclick=()=>{
  if (playing) return pause();
  origin=performance.now()-(desired===last ? 0 : times[desired]!);
  playing=true; put("play","Pause"); requestAnimationFrame(animate);
};
seek.max=String(last);
seek.oninput=()=>jump(Number(seek.value));
$("prev").onclick=()=>jump(desired-1);
$("next").onclick=()=>jump(desired+1);
$("previousGap").onclick=()=>{
  const idx=atOrBefore(gaps,desired-1,g=>g.index);
  if (gaps[idx]) jump(gaps[idx]!.index);
};
$("nextGap").onclick=()=>{
  const next=gaps.find(g=>g.index>desired);
  if (next) jump(next.index);
};
strip.onclick=e=>jump(timeIndex(e.offsetX/strip.clientWidth*report.elapsedMs));
events.add(new Option("Select interval",""));
for (const m of marks)
  events.add(new Option(labels[m.kind]+" · "+clock(m.start)+" · "+duration(m.end-m.start),String(m.index)));
for (const p of pockets)
  events.add(new Option("Area · "+clock(p.start)+" · "+duration(p.end-p.start)+" · "+p.path.toFixed(1)+" m traveled / "+
      p.net.toFixed(1)+" m net",String(p.index)));
events.onchange=()=>{ if (events.value) jump(Number(events.value)); };
function refresh() { if (!busy && rendered) { terrain(rendered,shown);timeline(shown); } }
$("down").onclick=()=>{yOffset--;refresh();};
$("up").onclick=()=>{yOffset++;refresh();};
$("reset").onclick=()=>{yOffset=0;refresh();};
$("projection").onchange=$("radius").onchange=refresh;
window.addEventListener("resize",refresh);
stats();
jump(0);
