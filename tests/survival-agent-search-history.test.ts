import { expect, test } from "bun:test";
import { SearchHistory } from "../src/strategist/search-history.ts";

const item = { kind:"mine_ore", target:"iron" };
const spawn = {
  tick:10, life:1, visit:1, dimension:"minecraft:overworld", x:0, y:64, z:0,
  tools:{stable:true}, inventory:{}, activeTask:item, queuedTasks:[],
  portal:{casting:{anchor:{x:1,y:64,z:2},ready:false,inProgress:false,validSite:true}},
  recentReceipts:[{...item,id:"first",tick:5,outcome:"failed"}],
};

test("a fresh survey label and an old receipt cannot disguise returning to the same unsupported site", () => {
  const h = new SearchHistory();
  h.observe(spawn);
  expect(h.advice(spawn)).toBe("");
  for (let i=1;i<=27;i++) h.observe({...spawn,x:4*i,tick:10+i*20,activeTask:{kind:"explore",target:"seek:travel "+i}});
  const back = {...spawn,tick:2000};
  h.observe(back);
  expect(h.advice(back)).toContain("1 short iron searches, 1 returns");
  expect(h.advice(back)).toContain("E.");
  h.observe({...back,tick:2001,inventory:{raw_iron:3},tools:{stable:false}});
  expect(h.advice(back)).toContain("1 returns");
  h.observe({...back,tick:2002,inventory:{raw_iron:3}});
  expect(h.advice(back)).toBe("");
});

test("repeated food shortfalls persist across unrelated tasks and clear after a successful harvest or visit change", () => {
  const h = new SearchHistory();
  const meal = {kind:"gather_food",target:"food"};
  const s = {...spawn,activeTask:meal,recentReceipts:[1,2].map(n=>({...meal,id:"meal"+n,tick:n,outcome:"partial"}))};
  h.observe(s);
  h.observe({...s,tick:15});
  expect(h.advice(s)).toContain("2 food attempts");
  h.observe({...s,tick:20,recentReceipts:[{...meal,id:"last",tick:19,outcome:"completed"}]});
  expect(h.advice(s)).toBe("");
  h.observe({...s,tick:25,visit:2,recentReceipts:[]});
  expect(h.advice(s)).toBe("");
});
