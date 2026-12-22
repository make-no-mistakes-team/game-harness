export interface Position { x: number; y: number; z: number }
export interface Policy {
  complete?: boolean;
  revision: number;
  goals: {want: "STOCK"|"SEE"|"HUNT"|"EXPLORE"|"REACH"|"ENTER"; subject: string; count: number;
    at: Position|null; priority: number}[];
  forbidden: string[];
  reserve: Record<string,number>;
  preference: Record<string,number>;
}
export interface Observation extends Position {
  tick: number; life: number; visit: number; dimension: string; revision: number;
  health: number; food: number; inventory: Record<string,number>;
  motion?: {state: string; ticks: number; travel: number; extent: number};
  stalledTicks?: number;
  method: string; reason: string; effect: string; goal: string;
  choices: {id:string; score:number; reason:string; verb?:string; subject?:string; at?:Position}[]; rejected: string[];
  landmarks: {cell: Position; id:string; age:number}[];
  contacts: {id:number; kind:string; position:Position; hostile:boolean; attacking:boolean; drop?:string|null}[];
}
export interface PlayerLink {
  latest(): Observation | undefined;
  publish(policy: Policy, basis: Observation | undefined): void;
}
