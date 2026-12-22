package io.gameharness.player;

import java.util.Map;

/** Forecast shared inputs for the next metal batch. Each demand is a
 * desired stock level, never a permission to debit protected resources.
 * Recompute from the pack, stations and held tools after every change. */
final class Provisioning {
    record Materials(int ore,int stone,int boards) {}

    static int units(String goal,String material) {
        if(goal.equals(material))return 1;
        var recipe=Provision.recipe(goal);
        if(recipe==null)return 0;
        int n=0;
        for(var slot:recipe.cells())if(slot.equals(material))n++;
        return n;
    }

    static Materials metal(Scene s,Policy policy,String goal,int count,boolean table,boolean furnace) {
        var free=Provision.spendable(s,policy);
        int pieces=Math.max(0,count-Provision.stock(s,goal));
        boolean direct=goal.equals("iron_ingot");
        int iron=units(goal,"iron_ingot")*pieces-(direct?0:free.getOrDefault("iron_ingot",0));
        if(iron<=0 || !policy.permits("smelt"))return null;
        iron=Math.min(8,iron);
        int ore=Math.max(0,iron-free.getOrDefault("raw_iron",0));
        boolean stoneTool=ore>0 && Deliberation.pick(s,"iron_ore")==null;
        int rock=stoneTool ? units("stone_pickaxe","stone"):0;
        if(!furnace && free.getOrDefault("furnace",0)==0)rock+=units("furnace","stone");
        int stone=Math.max(0,rock-sum(free,"stone"));
        boolean woodTool=stone>0 && Deliberation.pick(s,"stone")==null;
        int handles=units(goal,"stick")*pieces+(stoneTool?units("stone_pickaxe","stick"):0)
            +(woodTool?units("wooden_pickaxe","stick"):0);
        int boards=woodTool?units("wooden_pickaxe","planks"):0;
        int shortage=handles-free.getOrDefault("stick",0);
        if(shortage>0)boards+=((shortage+3)/4)*units("stick","planks");
        if(!table && free.getOrDefault("crafting_table",0)==0)boards+=units("crafting_table","planks");
        if(free.getOrDefault("coal",0)+free.getOrDefault("charcoal",0)==0)boards+=(2*iron+2)/3;
        return new Materials(ore,stone,Math.max(0,boards-sum(free,"planks")));
    }

    private static int sum(Map<String,Integer> items,String family) {
        int n=0;
        for(var entry:items.entrySet())if(Provision.matches(family,entry.getKey()))n+=entry.getValue();
        return n;
    }
}
