// The fixtures use the same physical tasks for the actor snapshot and for
// assertions about the next job. Feed the model-facing side actual outcomes.
type Activity = {kind: string;target: string;count: number;x?:number|null;y?:number|null;z?:number|null};
function result(t: Activity) {
  const at = t.x == null ? null : {x:t.x,y:t.y,z:t.z};
  switch (t.kind) {
    case "craft": case "smelt": return {outcome:"supply", by:t.kind, item:t.target, stock:t.count, at};
    case "gather_block": case "gather_wood": case "gather_food": case "mine_ore":
      return {outcome:"supply", by:"gather", item:t.target, stock:t.count, at};
    case "barter": return {outcome:"use",barter:t.target, maxIngots:t.count, at};
    case "hunt_entity": return {outcome:"engage",hunt:t.target,gain:t.count,at};
    case "collect_drops": return {outcome:"supply",pickup:t.target,gain:t.count,at};
    case "navigate": return {outcome:"reach", landmark:t.target, radius:t.count, at};
    case "explore": {
      const match = /^seek:(?:(surface|underground):)?(.+)$/.exec(t.target);
      if (!match) return {outcome:"survey",scout:t.target,blocks:t.count};
      return {outcome:"survey",purpose:match[2],terrain:match[1]??"here",blocks:t.count,bearing:at};
    }
    default: throw new Error("Unmapped fixture activity: " + t.kind);
  }
}

export function submission(data: Record<string,unknown>) {
  const {tasks,fieldWork,...args} = data;
  return {rationale:"Plan next work", memoryNotes:"", excavationMode:"safe_staircase", combatStance:"auto",
    descentMethod:"auto", waitStyle:"auto", replaceQueue:false, goalComplete:false, observation:null,
    onEnd:null, encounter:null, standing:null, ...args,
    tasks: Array.isArray(tasks) ? tasks.map(t => ({path:["Gather"],label:t.target,dependsOnPrevious:false,result:result(t)})) : [],
    fieldWork: Array.isArray(fieldWork) ? fieldWork.map(t => ({when:t.when,result:result(t)})) : null};
}
