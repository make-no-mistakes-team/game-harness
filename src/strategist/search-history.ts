// A 96-block survey can meet its quota while taking the player through
// the same forest for a fourth time. Keep that history across plan edits
// and conversation handoffs. Remember visits, never infer what is hidden.
type Place = {x:number; y:number; z:number};
type Sample = Place & {
  tick:number; life:number; visit?:number; dimension:string;
  tools?: {stable:boolean};
  inventory: Record<string,number>;
  activeTask?: {kind:string; target:string} | null;
  fieldWork?: {kind:string; target:string}[];
  queuedTasks: {kind:string; target:string}[];
  portal?: {casting?: {anchor?: Place; ready:boolean; validSite:boolean; inProgress:boolean}};
  recentReceipts: {id:string; kind:string; target:string; tick:number; outcome:string}[];
};
const distance = (a:Place,b:Place) => Math.hypot(a.x-b.x,a.z-b.z);
const point = (p:Place) => ({x:Math.floor(p.x),y:Math.floor(p.y),z:Math.floor(p.z)});
const bearings = ["E","SE","S","SW","W","NW","N","NE"];
const count = (s:Sample, item:string) => s.inventory[item] ?? 0;
const iron = (s:Sample) => count(s,"raw_iron") + count(s,"iron_ingot");
type Anchor = {at:Place; far:boolean; returns:number; sectors:Set<number>};

export class SearchHistory {
  private scope = "";
  private last?: Place & {tick:number};
  private lastReceipt = -1;
  private stableIron?: number;
  private distance = 0;
  private searches = 0;
  private foodMisses = 0;
  private anchors: Anchor[] = [];
  private visits = new Set<string>();
  private recent: boolean[] = [];
  private lastSector = "";

  observe(s:Sample) {
    const scope = JSON.stringify([s.life, s.visit, s.dimension]);
    if (this.scope !== scope) {
      this.scope = scope;
      this.anchors = [];
      this.last = undefined;
      this.lastReceipt = -1;
      this.stableIron = undefined;
      this.clearSearch();
      this.foodMisses = 0;
    }
    const p = this.last;
    if (p && s.tick <= p.tick) return;
    if (s.tools?.stable) {
      if (this.stableIron !== undefined && iron(s) > this.stableIron) this.clearSearch();
      this.stableIron = iron(s);
    }
    for (const r of s.recentReceipts) {
      if (r.tick <= this.lastReceipt || r.outcome === "interrupted" || r.outcome === "replaced") continue;
      if (r.kind === "gather_food") {
        if (r.outcome === "completed") this.foodMisses = 0;
        else this.foodMisses++;
      }
      if ((r.kind === "mine_ore" || r.kind === "explore_cave") && r.target === "iron"
          && ["partial","blocked","failed","timeout"].includes(r.outcome)) this.searches++;
    }
    for (const r of s.recentReceipts) this.lastReceipt = Math.max(this.lastReceipt,r.tick);
    const quote = s.portal?.casting, pos = quote?.anchor;
    if (quote?.validSite && pos && [pos.x,pos.y,pos.z].every(Number.isFinite) && distance(s,pos) <= 32
        && !this.anchors.some(a => distance(pos,a.at) < 40 && Math.abs(pos.y-a.at.y)<16)) {
      if (this.anchors.length >= 8) this.anchors.shift();
      this.anchors.push({at:point(pos),far:false,returns:0,sectors:new Set()});
    }
    for (const a of this.anchors) {
      const d = distance(s,a.at);
      if (d >= 64 && d <= 240) {
        const angle = Math.atan2(s.z-a.at.z,s.x-a.at.x);
        a.sectors.add((Math.round(angle*4/Math.PI)+8)%8);
      }
      if (d >= 80) a.far = true;
      if (a.far && d <= 30 && Math.abs(s.y-a.at.y)<18) {
        a.returns++;
        a.far = false;
      }
    }
    if (!p || s.tick - p.tick > 60) { this.last = {...point(s),tick:s.tick}; return; }
    const here = point(s);
    const n = distance(p,here);
    if (n < 3) return;
    this.last = {...here,tick:s.tick};
    if (n > 30) return;
    this.distance += n;
    const key = [Math.floor(s.x/16),Math.floor(s.y/10),Math.floor(s.z/16)].join(",");
    if (key === this.lastSector) return;
    this.lastSector = key;
    this.recent.push(this.visits.has(key));
    if (this.recent.length > 20) this.recent.shift();
    this.visits.add(key);
    if (this.visits.size > 2048) this.visits.delete(this.visits.values().next().value!);
  }

  private clearSearch() {
    this.distance = this.searches = 0;
    this.visits.clear();
    this.recent = [];
    this.lastSector = "";
    for (const a of this.anchors) {
      a.returns = 0;
      a.far = false;
      a.sectors.clear();
    }
  }

  advice(s: Sample) {
    if (s.dimension !== "minecraft:overworld" || !s.tools?.stable || s.portal?.casting?.ready ||
        s.portal?.casting?.inProgress) return "";
    const orders = [s.activeTask,...s.queuedTasks,...(s.fieldWork ?? [])];
    const forage = orders.some(t => t?.kind === "gather_food");
    const searching = orders.some(t => t && (t.kind === "mine_ore" || t.kind === "explore_cave") && t.target === "iron");
    const parts:string[] = [];
    if (forage && this.foodMisses >= 2)
      parts.push(`${this.foodMisses} food attempts have ended short since the last completion. Check the actual food gain and accessible targets. If you reach a group, gather a useful batch before leaving.`);
    if (this.recent.length >= 10 && this.recent.filter(Boolean).length >= .7 * this.recent.length)
      parts.push(`Of the last ${this.recent.length} region crossings, ${this.recent.filter(Boolean).length} were revisits. Is the return paying for itself?`);
    const nearest = this.anchors.slice().sort((a,b)=>distance(s,a.at)-distance(s,b.at))[0];
    if (nearest && (searching || this.searches > 0) && !count(s,"bucket") && !count(s,"water_bucket")
        && !count(s,"lava_bucket") && iron(s)<3 && (this.searches >= 2 || nearest.returns > 0)) {
      const tried = [...nearest.sectors].map(i=>bearings[i]).join(", ");
      parts.push(`Since the last iron gain or start, ${Math.round(this.distance)} sampled blocks traveled, ${this.searches} short iron searches, ${nearest.returns} returns from 80+ blocks away to the same bank area near ${JSON.stringify(nearest.at)}. Sectors already traveled 64–240 blocks from there: ${tried||"none"}. Keep the site for later. Going back without missing supplies needs new evidence. Choose a genuinely different source of exposed rock, a safer cave approach or a different method. A new task label or net distance cannot establish new exposure.`);
    }
    return parts.join(" ");
  }
}
