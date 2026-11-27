package io.gameharness.bedwars;

import java.util.ArrayList;
import java.util.List;

/** Match rules are independent of client behavior and Minecraft transport. */
public final class BedWarsRules {
    public enum Phase { PREPARING, RUNNING, FINISHED }
    public enum Life { ALIVE, WAITING, ELIMINATED }
    public record Result(String reason, Integer winner) {}

    private final List<String> players;
    private final boolean[] beds = {true, true, true, true};
    private final Life[] lives = {Life.ALIVE, Life.ALIVE, Life.ALIVE, Life.ALIVE};
    private final long[] respawnAt = new long[4];
    private final long durationTicks;
    private final long respawnTicks;
    private Phase phase = Phase.PREPARING;
    private long startedAt;
    private Result result;

    public BedWarsRules(List<String> players, long durationTicks, long respawnTicks) {
        if (players.size() != 4 || players.stream().distinct().count() != 4
            || players.stream().anyMatch(name -> !name.matches("[A-Za-z0-9_]{1,16}"))
            || durationTicks <= 0 || respawnTicks < 0)
            throw new IllegalArgumentException("Four distinct player names and finite match limits are required");
        this.players = List.copyOf(players);
        this.durationTicks = durationTicks;
        this.respawnTicks = respawnTicks;
    }

    public List<String> players() { return players; }
    public Phase phase() { return phase; }
    public Result result() { return result; }
    public boolean bedAlive(int team) { return beds[team]; }
    public Life life(int team) { return lives[team]; }
    public long respawnAt(int team) { return respawnAt[team]; }
    public int team(String player) { return players.indexOf(player); }

    public boolean start(long tick, List<String> connected) {
        if (phase != Phase.PREPARING || !connected.containsAll(players)) return false;
        startedAt = tick;
        phase = Phase.RUNNING;
        return true;
    }

    public boolean destroyBed(int owner, int attacker) {
        if (phase != Phase.RUNNING || owner == attacker || !beds[owner] || lives[attacker] != Life.ALIVE) return false;
        beds[owner] = false;
        return true;
    }

    public boolean die(int team, long tick) {
        if (phase != Phase.RUNNING || lives[team] != Life.ALIVE) return false;
        lives[team] = beds[team] ? Life.WAITING : Life.ELIMINATED;
        respawnAt[team] = tick + respawnTicks;
        return true;
    }

    public boolean canRespawn(int team, long tick) {
        return phase == Phase.RUNNING && lives[team] == Life.WAITING && tick >= respawnAt[team];
    }

    public boolean respawn(int team, long tick) {
        if (!canRespawn(team, tick)) return false;
        lives[team] = Life.ALIVE;
        return true;
    }

    /** Called after all deaths for the server tick, including simultaneous elimination. */
    public Result endTick(long tick) {
        if (phase != Phase.RUNNING) return null;
        List<Integer> remaining = new ArrayList<>();
        for (int team = 0; team < 4; team++) if (lives[team] != Life.ELIMINATED) remaining.add(team);
        if (remaining.isEmpty()) return finish("simultaneous_elimination", null);
        if (remaining.size() == 1) return finish("last_team", remaining.getFirst());
        if (tick - startedAt >= durationTicks) return finish("time_limit", null);
        return null;
    }

    public Result abort(String reason) {
        if (phase == Phase.FINISHED) return null;
        return finish(reason, null);
    }

    private Result finish(String reason, Integer winner) {
        result = new Result(reason, winner);
        phase = Phase.FINISHED;
        return result;
    }
}
