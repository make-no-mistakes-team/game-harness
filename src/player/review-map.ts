import type { Tick } from "./review-evidence.ts";

export type Sample = NonNullable<Tick["seen"]>[number];
export type Block = Sample & { index:number };
export type Chunk = Tick[];
export interface ChunkInfo { start:number; times:number[]; bounds:Bounds|null }

export type Bounds = { x:number; z:number; east:number; south:number };

export function extent(rows:Tick[]):Bounds|null {
  let box:Bounds|null = null;
  for (const t of rows) for (const b of t.seen ?? []) {
    if (!box) box = {x:b.x,z:b.z,east:b.x,south:b.z};
    else {
      box.x=Math.min(box.x,b.x); box.z=Math.min(box.z,b.z);
      box.east=Math.max(box.east,b.x); box.south=Math.max(box.south,b.z);
    }
  }
  return box;
}

export function cellKey(cell:Sample): string { return cell.x+","+cell.y+","+cell.z; }

// A branch's past observations remain available on a return to the same
// dimension. Rebuild on rewind before exposing any cells to the display.
export class PrefixMap {
  private scope = "";
  private cursor = -1;
  private readonly cells = new Map<string,Block>();
  private box?:Bounds;

  intersects(bounds:Bounds|null) {
    const b=this.box;
    return !!bounds && (!b || b.x<=bounds.east && b.east>=bounds.x && b.z<=bounds.south && b.south>=bounds.z);
  }

  advance(dimension:string, through:number, index:number, tick:Tick) {
    if (index <= this.cursor || dimension !== this.scope) throw Error("Map observations out of order");
    if (index > through) throw Error("Observation beyond replay cursor");
    if (tick.dimension === dimension) {
      const b=this.box;
      for (const cell of tick.seen ?? []) {
        if (b && (cell.x<b.x || cell.x>b.east || cell.z<b.z || cell.z>b.south)) continue;
        this.cells.set(cellKey(cell),{...cell,index});
      }
    }
    this.cursor = index;
  }

  begin(dimension:string, through:number, center?:{x:number;z:number}) {
    // Keep only nearby columns in RAM. The observation prefix can
    // reconstruct them if the player leaves this region and returns.
    const b=this.box;
    const relocate=center && (!b || center.x-33<b.x || center.x+33>b.east || center.z-33<b.z || center.z+33>b.south);
    if (this.scope !== dimension || through < this.cursor || relocate) {
      this.cells.clear();
      this.box=center ? {x:center.x-64,z:center.z-64,east:center.x+64,south:center.z+64} : undefined;
      this.scope = dimension;
      this.cursor = -1;
    }
    return this.cursor + 1;
  }

  // At each column take the highest witnessed non-air block below
  // the cut plane. Unknown columns stay empty. No terrain extrapolation.
  slice(x:number, y:number, z:number, radius:number) {
    const out:Block[] = [];
    for (let dx=-radius;dx<=radius;dx++) for (let dz=-radius;dz<=radius;dz++) {
      for (let dy=0;dy>=-8;dy--) {
        const cell = this.cells.get([x+dx,y+dy,z+dz].join(","));
        if (!cell || /(?:^|[_:])air$/.test(cell.id)) continue;
        out.push(cell);
        break;
      }
    }
    return out;
  }
}
