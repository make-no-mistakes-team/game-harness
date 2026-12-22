import { expect,test } from "bun:test";
import { link, mkdir, mkdtemp, readFile, realpath, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { distribution, Evidence, recordSchema, type Tick } from "../src/player/review-evidence.ts";
import { extent, PrefixMap } from "../src/player/review-map.ts";
import { writeReview } from "../src/player/review.ts";

function frame(tick:number, patch:Partial<Tick>={}): Tick {
  return { tick, ms:tick*50, life:1,visit:1, dimension:"minecraft:overworld",
    x:0,y:75,z:1,yaw:25,pitch:-3,method:"travel",goal:"supplies",effect:"",hold:"",
    choices:[],rejected:[],revision:1,reason:"observed route",...patch };
}
test("a changing aim, method and revision do not shorten a continuous stall",()=>{
  const e=new Evidence();
  for (let i=0;i<=6000;i++) e.add(frame(i,{
    method:i%2?"walk":"look", yaw:i*2,revision:i, x:Math.sin(i),
    effect:i===202 || i>500 ? "gain" : "",
  }));
  e.add({end:true,ms:300000});
  expect(e.report()).toMatchObject({
    ticks:6001, closed:true, blocked:true, incomplete:false, requiresHumanReview:true,
    stalls:{count:2,maxMs:14900,totalMs:24950,overLimit:2},
  });
  expect(e.spans[0]).toEqual({start:0,end:10050,index:0,kind:"unconfirmed"});
});

test("strict ten second threshold, nearest-rank p95 and denominator sensitivity",()=>{
  const e=new Evidence();
  for (let i=0;i<=200;i++) e.add(frame(i));
  expect(e.report().stalls.overLimit).toBe(0);
  e.add(frame(201));
  expect(e.report().stalls.overLimit).toBe(1);
  const d = new Evidence();
  let i=0;
  d.add(frame(i));
  for (const n of [190,...Array(19).fill(12)]) {
    for(let k=0;k<n;k++) d.add(frame(++i));
    d.add(frame(++i,{effect:"step arrived"}));
  }
  d.add({end:true,ms:i*50});
  expect(d.report()).toMatchObject({
    blocked:false, dilution:true, stalls:{count:20,meanMs:1045,p95Ms:600,maxMs:9500},
    oneSecond:{count:1,meanMs:9500}, requiresHumanReview:true,
  });
  expect(distribution([]).meanMs).toBeNull();
});

test("holds refer to upcoming inputs, gains settle prior inputs and missing evidence remains unknown",()=>{
  const e=new Evidence();
  for(let i=0;i<=240;i++) e.add(frame(i,{hold:i%2===0?"under fire":""}));
  expect(e.report()).toMatchObject({closed:false,incomplete:true,holds:{count:120},noEffect:{maxMs:12000}});
  e.add(frame(241,{effect:"loot in stock"}));
  e.add(frame(243));
  e.add(frame(250));
  e.add(frame(251,{life:2}));
  e.add({end:true,ms:12600});
  expect(e.report()).toMatchObject({closed:true,incomplete:true,unknown:{totalMs:500},stalls:{count:121}});
  expect(e.spans.at(-2)?.kind).toBe("unknown");
  expect(()=>e.add(frame(260))).toThrow();
});

test("an observation can disappear, cannot cross dimensions and cannot be seen when rewinding",()=>{
  const state=new PrefixMap();
  const cell={x:1,y:74,z:2};
  const rows=[frame(0),frame(1,{seen:[{...cell,id:"diamond_ore"}]}),
    frame(2,{seen:[{...cell,id:"air"}]}),frame(3,{dimension:"minecraft:the_nether",visit:2})];
  function view(i:number) {
    const dim=rows[i]!.dimension;
    for(let n=state.begin(dim,i);n<=i;n++) state.advance(dim,i,n,rows[n]!);
    return state.slice(0,75,1,3);
  }
  expect(view(0)).toEqual([]);
  expect(view(1)[0]?.id).toBe("diamond_ore");
  expect(view(2)).toEqual([]);
  expect(view(1)[0]?.id).toBe("diamond_ore");
  expect(view(0)).toEqual([]);
  expect(view(3)).toEqual([]);
  expect(()=>state.advance(rows[3]!.dimension,3,4,frame(4))).toThrow();
});

async function temp(fn:(dir:string,path:string)=>Promise<void>) {
  const dir=await realpath(await mkdtemp(join(tmpdir(),"review-")));
  const path=join(dir,"player","ticks.jsonl");
  try { await mkdir(join(dir,"player"),{mode:0o700}); await fn(dir,path); }
  finally {await rm(dir,{recursive:true,force:true});}
}

test("distant columns can be restored by replaying only the relevant observed prefix",()=>{
  const map=new PrefixMap();
  const home=frame(0,{seen:[{x:0,y:75,z:1,id:"oak_log"}]});
  const distant=frame(1,{x:256,seen:[{x:256,y:75,z:1,id:"stone"}]});
  const back=frame(2);
  expect(map.begin(home.dimension,0,home)).toBe(0);
  expect(map.intersects(extent([home]))).toBeTrue();
  expect(map.intersects(extent([distant]))).toBeFalse();
  expect(map.intersects(extent([back]))).toBeFalse();
  map.advance(home.dimension,0,0,home);
  expect(map.begin(distant.dimension,1,distant)).toBe(0);
  map.advance(distant.dimension,1,1,distant);
  expect(map.slice(0,75,1,2)).toEqual([]);
  expect(map.begin(back.dimension,2,back)).toBe(0);
  map.advance(home.dimension,2,0,home);
  map.advance(back.dimension,2,2,back);
  expect(map.slice(0,75,1,2)[0]?.id).toBe("oak_log");
});

test("offline report includes all batches and only requested data",async()=>{
  await temp(async(dir,path)=>{
    const rows=Array.from({length:1100},(_,i)=>({...frame(i),opaquePrompt:"leak-this",reason:"Bearer secret",
      method:"</script><img src=x>",choices:[{id:"A",score:1,reason:"safe",unexpected:"leak-this"}],
      seen:[{x:0,y:74,z:0,id:i<800?"stone":"air"}]}));
    await writeFile(path,[...rows,{end:true,ms:55000}].map(s=>JSON.stringify(s)).join("\n"));
    const report=await writeReview(dir);
    expect(report.stalls).toMatchObject({count:1,maxMs:55000});
    const result=join(dir,"player","review.html");
    expect((await stat(result)).mode & 0o077).toBe(0);
    const html=await readFile(result,"utf8");
    expect(html).toContain("connect-src 'none'");
    expect(html).not.toContain("<img src=x>");
    expect(html).not.toContain("leak-this");
    const samples=[...html.matchAll(/id="part\d+">([A-Za-z0-9+/=]+)<\/script>/g)].flatMap(([,part])=>{
      const text=new TextDecoder().decode(Bun.gunzipSync(Buffer.from(part!,"base64")));
      expect(text).not.toContain("leak-this");
      expect(text).not.toContain("Bearer secret");
      return JSON.parse(text) as Tick[];
    });
    expect(samples).toHaveLength(1100);
    expect(samples[0]?.seen?.[0]?.id).toBe("stone");
    expect(samples[799]?.seen).toEqual([]);
    expect(samples[800]?.seen?.[0]?.id).toBe("air");
    await expect(writeReview(dir)).rejects.toThrow();
    expect(await readFile(result,"utf8")).toBe(html);
  });
});

test("reject malformed or unordered records and refuse links",async()=>{
  const e=new Evidence();
  e.add(frame(1));
  expect(()=>e.add(frame(1))).toThrow();
  expect(()=>e.add(frame(2,{ms:1}))).toThrow();
  expect(recordSchema.safeParse({...frame(1),pitch:NaN}).success).toBeFalse();
  await temp(async(dir,path)=>{
    const other=join(dir,"another");
    await writeFile(other,JSON.stringify(frame(0)));
    await symlink(other,path);
    await expect(writeReview(dir)).rejects.toThrow();
    await rm(path); await link(other,path);
    await expect(writeReview(dir)).rejects.toThrow();
    await rm(path); await writeFile(path,"{broken");
    await expect(writeReview(dir)).rejects.toThrow(/record 1/);
    expect(await Bun.file(join(dir,"player","review.html")).exists()).toBeFalse();
  });
});

test("repeated motion in a pocket stays visible independently of claimed effects",()=>{
  const moving=new Evidence(), crossing=new Evidence();
  for(let i=0;i<320;i++) {
    moving.add(frame(i,{x:Math.sin(i*.09)*2,effect:"new step"}));
    crossing.add(frame(i,{x:i*.1,effect:"new step"}));
  }
  expect(moving.report().pocketChecks).toBe(1);
  expect(moving.pockets[0]!.path).toBeGreaterThan(20);
  expect(moving.report().stalls.count).toBe(0);
  expect(crossing.report().pocketChecks).toBe(0);
});
