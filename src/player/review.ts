import { constants } from "node:fs";
import { link, lstat, open, readFile, realpath, unlink } from "node:fs/promises";
import { basename, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { randomUUID } from "node:crypto";
import { Evidence, recordSchema, type Tick } from "./review-evidence.ts";
import { cellKey, extent, type ChunkInfo } from "./review-map.ts";
import { layout } from "./review-layout.ts";

const source = "ticks.jsonl";
export const output = "review.html";

function encode(value:unknown) {
  return JSON.stringify(value).replaceAll("<", "\\u003c");
}

// One HTML file, even for an hour-long run. Read evidence sequentially,
// compress each batch independently and let the viewer decode on demand.
// Only received observations, and no loaded chunks or saved world, enter it.
export async function writeReview(directory:string) {
  const run = resolve(directory);
  const dir = join(run,"player");
  if (await realpath(dir) !== dir || !(await lstat(dir)).isDirectory())
    throw Error("Use a physical player directory");
  const dest = join(dir,output);
  const tmp = join(dir,".review-"+randomUUID());
  const input = await open(join(dir,source), constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = await input.stat();
    if (!stat.isFile() || stat.nlink !== 1) throw Error("Require a regular unlinked trace");
    const page = await open(tmp,"wx",0o600);
    try {
      const audit = new Evidence();
      const chunks:ChunkInfo[] = [];
      const last = new Map<string,string>();
      let startsAt = 0, batch:Tick[] = [], cells = 0, lineNumber=0;
      const flush = async () => {
        if (!batch.length) return;
        const data = Buffer.from(Bun.gzipSync(encode(batch))).toString("base64");
        await page.writeFile('<script type="application/octet-stream" id="part'+chunks.length+'">'+data+'</script>\n');
        chunks.push({start:startsAt,bounds:extent(batch),times:batch.map(t=>t.ms)});
        startsAt += batch.length;
        batch = [];
        cells = 0;
      };

      // Bundle the checked-in viewer only. No path or code comes from the trace.
      const client = await Bun.build({
        entrypoints:[join(import.meta.dir,"review-browser.ts")],
        target:"browser", format:"iife", minify:true,
      });
      if (!client.success || client.outputs.length !== 1) throw Error("Could not bundle viewer");
      const script = await client.outputs[0]!.text();
      if (/<\/script/i.test(script)) throw Error("Invalid viewer bundle");
      const fontRoot = join(import.meta.dir,"../../node_modules/@fontsource");
      const fonts = await Promise.all(["nunito-latin-600","nunito-latin-800","pixelify-sans-latin-500"].map(async name => {
        const family = name.split("-latin-")[0]!;
        const path = join(fontRoot, family, "files", name+"-normal.woff2");
        const font = await readFile(path);
        return '@font-face{font-family:"'+family+'";font-weight:'+name.slice(-3)+';src:url(data:font/woff2;base64,'+font.toString("base64")+')}';
      }));
      const licenses = await Promise.all(["nunito","pixelify-sans"].map(name=>readFile(join(fontRoot,name,"LICENSE"),"utf8")));
      await page.writeFile(layout(fonts.join("\n")));
      await page.writeFile('<script type="application/json" id="licenses">'+encode(licenses)+'</script>\n');
      const stream = input.createReadStream({ autoClose:false });
      for await (const line of createInterface({input:stream,crlfDelay:Infinity})) {
        lineNumber++;
        let row;
        try {
          row = recordSchema.parse(JSON.parse(line));
        } catch { throw Error("Invalid player evidence at record "+lineNumber); }
        audit.add(row);
        if ("end" in row) continue;
        // Exact repeat observations yield no map change. Cache eviction
        // only adds redundant deltas. It never suppresses a changed cell.
        if (row.seen) row.seen = row.seen.filter(item=>{
          const key = row.dimension+"|"+cellKey(item);
          if (last.get(key) === item.id) return false;
          if (last.size >= 300_000) last.clear();
          last.set(key,item.id);
          return true;
        });
        cells += row.seen?.length ?? 0;
        batch.push(row);
        if (cells > 16_384 || batch.length >= 512) await flush();
      }
      await flush();
      const report = audit.report();
      const index = {chunks,spans:audit.spans,pockets:audit.pockets,report};
      await page.writeFile('<script type="application/json" id="index">'+encode(index)+'</script>\n<script>'+script+'</script></body></html>');
      await page.sync();
      const final = await input.stat();
      const pathStat = await lstat(join(dir,source));
      if (final.mtimeMs !== stat.mtimeMs || final.size !== stat.size || pathStat.ino !== stat.ino ||
          pathStat.dev !== stat.dev || final.nlink !== 1 || (await realpath(dir)) !== dir)
        throw Error("Evidence changed while rendering");
      // Exclusive publication: never overwrite a private report, a
      // symlink, another process's file or any player evidence.
      await link(tmp,dest);
      return report;
    } finally {
      await page.close();
      await unlink(tmp);
    }
  } finally { await input.close(); }
}

if (import.meta.main) {
  if (Bun.argv.length !== 3 || !basename(Bun.argv[2] ?? "")) {
    console.error("Usage: bun src/player/review.ts RUN");
    process.exitCode = 64;
  } else {
    try {
      const stats = await writeReview(Bun.argv[2]!);
      console.log(JSON.stringify({artifact:"player/"+output,...stats}));
      process.exitCode = stats.blocked ? 1 : stats.incomplete ? 2 : 0;
    } catch (error) {
      // Paths, trace contents and arbitrary parser diagnostics stay private.
      console.error((error as NodeJS.ErrnoException)?.code === "EEXIST"
        ? "Review already exists. Preserve it before creating another."
        : "Cannot create review. Check the directory and trace integrity.");
      process.exitCode = 3;
    }
  }
}
