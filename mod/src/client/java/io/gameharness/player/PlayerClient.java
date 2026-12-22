package io.gameharness.player;

import java.io.IOException;
import java.nio.file.*;
import java.util.Set;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;

/** The game thread is the only writer of physical controls. */
public final class PlayerClient implements ClientModInitializer {
    private static PlayerClient instance;
    private final Senses senses=new Senses();
    private final Motion motion=new Motion();
    private final Workshop workshop=new Workshop();
    private PlayerChannel link;
    private WorldMemory memory;
    private Executive executive;
    private Scene scene;
    private Executive.Decision decision;
    private int tick,life=1,visit=1,deathAt;
    private String dimension,goal,recipe;
    private boolean project;
    private boolean allowRespawn,dead,asked,finished,reported,done;
    private int menuRevision,opened;
    private String product;
    private Cell furnace;

    @Override public void onInitializeClient() {
        if(!Boolean.getBoolean("gh.agent.continuous"))return;
        Path root=Path.of(System.getProperty("gh.agent.dir"));
        goal=System.getProperty("gh.agent.goal");
        if(!Files.isDirectory(root) || goal==null || Boolean.getBoolean("gh.agent.reveal_ores")
            || System.getProperty("gh.agent.diagnostic_order")!=null)
            throw new IllegalStateException("Continuous control requires a supervised ordinary world");
        allowRespawn=Files.isRegularFile(root.resolve("allow-vanilla-respawn"),LinkOption.NOFOLLOW_LINKS);
        try {
            motion.profile(GazeProfile.load(root.resolve("player/gaze.json")));
            link=new PlayerChannel(root,goal);
            memory=new WorldMemory(root.resolve("player").resolve("world"));
            executive=new Executive(memory,goal,link.limits);
        } catch(IOException e) { throw new IllegalStateException("Could not initialize the private player session",e); }
        instance=this;
        ClientTickEvents.START_CLIENT_TICK.register(this::start);
        ClientTickEvents.END_CLIENT_TICK.register(this::end);
        ClientLifecycleEvents.CLIENT_STOPPING.register(this::shutdown);
        ScreenEvents.AFTER_INIT.register((mc,screen,w,h)->ScreenEvents.afterRender(screen).register(
            (win,context,x,y,delta)->{if(!done && workshop.busy())workshop.draw(context); else if(!done && executive.heat().busy())executive.heat().draw(context);}));
    }

    public static void render() {
        var controller=instance;
        if(controller==null || controller.done)return;
        var client=MinecraftClient.getInstance();
        if(controller.workshop.busy())controller.workshop.render(client);
        else if(controller.executive.heat().busy())controller.executive.heat().render(client);
        else controller.motion.render(client);
    }

    private void shutdown(MinecraftClient client) {
        if(done)return;
        done=true;instance=null;
        motion.release(client);
        try {executive.close();} finally {try {memory.close();} finally {link.close();}}
    }

    private void start(MinecraftClient client) {
        decision=null;
        if(done)return;
        if(link.stopping()) {
            shutdown(client);
            client.scheduleStop();
            return;
        }
        var body=client.player;
        if(body==null || client.world==null || client.interactionManager==null || body.getWorld()!=client.world)return;
        if(!body.isAlive() && !(client.currentScreen instanceof DeathScreen) && !dead)return;
        tick++;
        String here=client.world.getRegistryKey().getValue().toString();
        if(dimension!=null && !here.equals(dimension)) {
            visit++;recipe=null;workshop.reset();senses.reset();motion.release(client);
        }
        dimension=here;
        if(!body.isAlive() || client.currentScreen instanceof DeathScreen) {
            motion.release(client);
            if(!dead) {
                dead=true;asked=false;deathAt=tick;
                link.progress(tick,life,"death_screen",false,here,null,"death",false,false,true);
            } else if(allowRespawn&&!asked&&tick-deathAt>=24 && client.currentScreen instanceof DeathScreen) {
                asked=true;
                link.progress(tick,life,"respawn_requested",false,here,null,"respawning",false,false,true);
                body.requestRespawn();client.setScreen(null);
            }
            return;
        }
        boolean respawn=dead;
        if(dead){dead=false;life++;visit++;recipe=null;workshop.reset();senses.reset();}
        client.options.pauseOnLostFocus=false;
        if(client.currentScreen==null && client.isWindowFocused() && !client.mouse.isCursorLocked())client.mouse.lockCursor();
        if(finished) {motion.release(client);return;}
        scene=senses.sample(client,tick,life,visit);
        var revision=link.policy();
        var prior=executive.policy();
        if(revision!=null && revision.matches(scene) && executive.accept(revision.policy())) {
            reported=goal.equals("custom") && revision.complete() && revision.tick()>0;
            if(menuRevision==prior.revision() && !reported && prior.sameCommitment(executive.policy()))
                menuRevision=executive.revision();
            if(workshop.busy() && menuRevision!=executive.revision())workshop.cancel();
        }
        var advice=link.advice();
        if(advice!=null && advice.matches(scene) && advice.revision()==executive.revision())
            executive.recommend(advice.id(),advice.confidence(),advice.tick());
        decision=executive.tick(scene);
        senses.examine(executive.question());
        boolean won= switch(goal) {
            case "nether_portal" -> here.equals("minecraft:the_nether");
            case "wooden_pickaxe","stone_pickaxe","iron_pickaxe","diamond","diamond_pickaxe" -> scene.count(goal)>0;
            default -> false;
        };
        if(!scene.menu() && (won || reported))finished=true;
        if(finished)motion.release(client);
        else execute(client);
        // The strategy handoff and progress file identify the same
        // physical state, including a terminal tick between polls.
        project=link.shouldProject(scene,executive,decision,finished || respawn);
        if(project)
            link.progress(tick,life,"playing",true,here,scene,
                workshop.busy()?workshop.status():decision.reason(),won,reported,respawn);
    }

    private void execute(MinecraftClient client) {
        var heat=executive.heat();
        if(heat.busy()) {
            motion.release(client);
            if (menuRevision!=executive.revision())heat.cancel();
            heat.tick(client,scene,executive.policy(),null,0,null);
            return;
        }
        if(client.currentScreen instanceof FurnaceScreen && product!=null && tick-opened<=40) {
            motion.release(client);
            if(menuRevision==executive.revision())
                heat.tick(client,scene,executive.policy(),product,heat.requestedCount(product),furnace);
            if(!heat.busy() && client.player.currentScreenHandler.getCursorStack().isEmpty())client.player.closeHandledScreen();
            product=null;
            return;
        }
        if(workshop.busy()) {
            motion.release(client);workshop.tick(client,scene,null,executive.policy());return;
        }
        if(client.currentScreen instanceof CraftingScreen && recipe!=null && tick-opened<=40) {
            motion.release(client);
            if(menuRevision==executive.revision())workshop.tick(client,scene,recipe,executive.policy());
            if(!workshop.busy() && client.player.currentScreenHandler.getCursorStack().isEmpty())client.player.closeHandledScreen();
            recipe=null;
            return;
        }
        if(scene.menu()){motion.release(client);return;}
        var input=decision.frame();
        if(decision.recipe()!=null) {
            motion.release(client);menuRevision=executive.revision();
            workshop.tick(client,scene,decision.recipe(),executive.policy());return;
        }
        if(input.item()!=null && input.action()!=Frame.Action.BLOCK && !Workshop.onBelt(client,input.item())) {
            if(workshop.stage(client,scene,input.item(),executive.policy())) {
                menuRevision=executive.revision();
                motion.release(client);return;
            }
        }
        if(decision.method().equals("craft") && input.action()==Frame.Action.USE) {
            recipe=executive.currentSubject();opened=tick;menuRevision=executive.revision();
        }
        if(decision.method().equals("smelt") && input.action()==Frame.Action.USE) {
            product=executive.currentSubject();furnace=input.block();opened=tick;menuRevision=executive.revision();
        }
        motion.apply(client,scene,input);
    }
    private void end(MinecraftClient client) {
        if(!done && decision!=null) {
            executive.feedback(decision.frame(),motion.applied(),tick);
            link.publish(scene,executive,decision,motion.applied(),motion.takeSamples(),workshop.busy()?workshop.status():"",project);
        }
    }
}
