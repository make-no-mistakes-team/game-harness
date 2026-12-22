import { createServer, type Socket } from "node:net";
import { mkdir, unlink, writeFile, appendFile, readFile, lstat } from "node:fs/promises";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import type { Observation, PlayerLink, Policy } from "./link.ts";
import { Advice } from "./advice.ts";

/** One authenticated loopback connection per run. State projections may
 * coalesce. A policy is retained until a player connects. Raw provider
 * bodies and credentials have no place in this channel. */
export class PlayerTransport implements PlayerLink {
  private latestObservation?: Observation;
  private policy?: string;
  private actor?: Socket;
  private connections = new Set<Socket>();
  private readonly server = createServer(socket => this.attach(socket));
  private readonly key = randomUUID();
  private log = Promise.resolve();
  private readonly advice: Advice;
  private closed = false;
  private readonly folder: string;
  private get endpoint() { return join(this.folder, "endpoint.json"); }

  constructor(dir:string, signal:AbortSignal, private authDirectory:string, private limits:string[],
              private problem:(reason:string)=>void) {
    this.folder = join(dir,"player");
    this.advice = new Advice(signal, {authDirectory,report: event=>{
      this.log = this.log.then(()=>appendFile(join(this.folder,"advice.jsonl"),
        JSON.stringify(event)+"\n",{mode:0o600})).catch(()=>this.problem("Could not record advisory evidence."));
    }});
  }
  stats() {return this.advice.stats();}
  latest() {return this.latestObservation;}

  async open() {
    await mkdir(this.folder,{recursive:true,mode:0o700});
    const gaze = join(this.authDirectory,"gaze.json");
    const stat=await lstat(gaze).catch((error: NodeJS.ErrnoException)=>{
      if(error.code!=="ENOENT")throw error;
    });
    if(stat){
      if(!stat.isFile()||stat.size>32768||stat.nlink!==1)throw Error("Invalid motion profile file.");
      const data=await readFile(gaze,"utf8");
      const profile=JSON.parse(data);
      if(profile?.version!==1||!Array.isArray(profile.bands)||profile.bands.length!==18)
        throw Error("Unknown motion model.");
      await writeFile(join(this.folder,"gaze.json"),data,{flag:"wx",mode:0o600});
    }
    await new Promise<void>((ok,fail)=>{
      this.server.once("error",fail);
      this.server.listen(0,"127.0.0.1",()=>{ this.server.off("error",fail);ok(); });
    });
    this.server.on("error",()=>this.problem("Local player connection failed."));
    const address = this.server.address();
    if (!address || typeof address === "string") throw Error("No local player address.");
    await writeFile(this.endpoint,JSON.stringify({port:address.port,key:this.key,limits:this.limits}),
      {flag:"wx",mode:0o600});
  }

  private send(body:string) {
    const peer = this.actor;
    if (!peer || peer.destroyed) return;
    if (peer.writableLength > 262144) {
      this.problem("Player stopped consuming decisions.");return;
    }
    peer.write(body+"\n");
  }
  publish(policy:Policy,basis:Observation|undefined) {
    if(this.closed) return;
    this.policy=JSON.stringify({policy, complete:policy.complete===true, tick:basis?.tick ?? 0, life:basis?.life ?? 1,
      visit:basis?.visit ?? 1, dimension:basis?.dimension ?? ""});
    this.send(this.policy);
  }
  private attach(socket:Socket) {
    if(this.closed || this.connections.size>=4){socket.destroy();return;}
    this.connections.add(socket);
    socket.setTimeout(5000,()=>socket.destroy());
    socket.setNoDelay(true);
    socket.on("error",()=>socket.destroy());
    socket.once("close",()=>{this.connections.delete(socket);if(this.actor===socket)this.actor=undefined;});
    socket.setEncoding("utf8");
    let buffer="";
    socket.on("data",chunk=>{
      buffer+=chunk;
      for (;;) {
        const i=buffer.indexOf("\n");
        if (i<0) {if(buffer.length>262144) socket.destroy();return;}
        if (i>262144) {socket.destroy();return;}
        const line=buffer.slice(0,i);buffer=buffer.slice(i+1);
        if(this.actor!==socket) {
          if(line!==this.key || this.actor) {socket.destroy();return;}
          this.actor=socket;socket.setTimeout(0);
          void unlink(this.endpoint).catch(()=>{});
          if(this.policy)this.send(this.policy);
          continue;
        }
        try {
          const s=JSON.parse(line) as Observation;
          if (!Number.isSafeInteger(s.tick) || s.tick<=(this.latestObservation?.tick??0) ||
              !Number.isSafeInteger(s.life) || !Number.isSafeInteger(s.visit) || !s.inventory ||
              !Array.isArray(s.choices)||!Array.isArray(s.landmarks)||!Array.isArray(s.contacts))
            throw Error("invalid state");
          this.latestObservation=s;
          this.advice.observe(s,(id,confidence)=>{
            const now=this.latestObservation;
            if(!now || now.revision!==s.revision || now.life!==s.life || now.visit!==s.visit ||
              now.dimension!==s.dimension || !now.choices.some(c=>c.id===id)) return;
            this.send(JSON.stringify({id,confidence,tick:s.tick,revision:s.revision,life:s.life,
              dimension:s.dimension,visit:s.visit}));
          });
        } catch {this.problem("Invalid player observation.");socket.destroy();return;}
      }
    });
  }

  async close() {
    this.closed=true;
    for(const peer of this.connections)peer.destroy();
    if (this.server.listening) await new Promise<void>(resolve=>this.server.close(()=>resolve()));
    await unlink(this.endpoint).catch(()=>{});
    await this.advice.close();
    await this.log;
  }
}
