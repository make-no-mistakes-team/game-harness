package io.gameharness.player;

import java.util.ArrayList;
import java.util.List;

/** A visible cluster can justify going to look, never harvesting an
 * inferred block. Repeated observations of the same patch are one clue. */
final class SearchCues {
    private static final List<String> CROWNS=List.of("oak_leaves","spruce_leaves","birch_leaves",
        "jungle_leaves","acacia_leaves","dark_oak_leaves","mangrove_leaves","cherry_leaves",
        "pale_oak_leaves","mangrove_roots");
    private final WorldMemory memory;
    private final List<Cell> checked=new ArrayList<>();
    private Cell held;
    private String material;
    private int began;
    private double nearest;

    SearchCues(WorldMemory memory) { this.memory=memory; }
    void reset(){checked.clear();held=null;}

    private boolean matches(String name,Scene.Voxel block) {
        if(block==null)return false;
        if(block.id().equals("mangrove_roots") || block.id().equals("muddy_mangrove_roots"))
            return Deliberation.source(name,"mangrove_log");
        if(!block.id().endsWith("_leaves"))return false;
        String log=block.id().substring(0,block.id().length()-7)+"_log";
        return Deliberation.source(name,log);
    }

    boolean active(Cell site,String goal) {
        return held!=null && held.equals(site) && material.equals(goal);
    }

    private boolean fresh(Cell position) {
        for(var tried:checked)if(tried.distance(position)<6)return false;
        return true;
    }

    void retire(Cell clue) {
        if(fresh(clue))checked.add(clue);
        if(clue.equals(held))held=null;
    }

    Cell woodland(Scene scene,String name) {
        if(!name.equals("logs") && !name.equals("wood") && !name.endsWith("_log"))return null;
        if(held!=null && name.equals(material)) {
            double remaining=scene.feet().horizontal(held);
            if(remaining+2<nearest) {nearest=remaining;began=scene.tick();}
            if(scene.tick()-began<=180 && matches(name,memory.read(held)))return held;
            retire(held);
        }
        var sites=new ArrayList<>(memory.nearest(scene.feet(),b->matches(name,b),160,80));
        if(sites.isEmpty()) {
            // A previous visit may have left every useful sighting on
            // disk. Recalled material guides a journey but cannot supply
            // a landing, contact, or proof of a trunk.
            for(var id:CROWNS)memory.distant(scene.feet(),id)
                .filter(p->p.horizontal(scene.feet())<=512 && matches(name,memory.read(p)))
                .ifPresent(sites::add);
        }
        // Prefer a lower, near edge that lets us see under the canopy.
        double best=Double.POSITIVE_INFINITY;
        Cell answer=null;
        for(var p:sites) {
            if(!fresh(p))continue;
            int adjacent=0;
            // Angular sampling yields sparse evidence at distance. More
            // observations improve confidence without making dense
            // clusters a prerequisite for investigating a real sighting.
            for(var neighbor:sites)if(p.horizontal(neighbor)<6)adjacent++;
            double gap=p.horizontal(scene.feet());
            if(gap<1)continue;
            double angle=Math.abs(MotionGesture.wrap(Math.toDegrees(Math.atan2(
                scene.feet().x()-p.x(),p.z()-scene.feet().z()))-scene.yaw()));
            double score=gap+Math.abs(p.y()-scene.feet().y()-1)*.7+angle/35
                -Math.min(adjacent,8)*.16+(memory.lastSeen(p)<0?3:0);
            if(score<best){best=score;answer=p;}
        }
        if(answer!=null) {
            held=answer;nearest=scene.feet().horizontal(answer);
            material=name;
            began=scene.tick();
        }
        return answer;
    }
}
