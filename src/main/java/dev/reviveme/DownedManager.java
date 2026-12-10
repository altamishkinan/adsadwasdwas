package dev.reviveme;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

public final class DownedManager {

    private static final long PERIOD_TICKS = 5L;
    private static final double DT = PERIOD_TICKS / 20.0;

    private final ReviveMe plugin;
    private final Map<UUID, DownedState> states = new HashMap<>();
    private final Set<Block> barriers = new HashSet<>();
    private BukkitTask task;
    /** Sneak taps of players who are carrying someone: [count, last tap in ms]. */
    private final Map<UUID, long[]> taps = new HashMap<>();
    /** Time (ms) a player last used /teriak. */
    private final Map<UUID, Long> lastShout = new HashMap<>();

    public DownedManager(ReviveMe plugin) {
        this.plugin = plugin;
    }

    public void start() {
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, PERIOD_TICKS, PERIOD_TICKS);
    }

    public void shutdown() {
        if (task != null) {
            task.cancel();
        }
        for (UUID id : new ArrayList<>(states.keySet())) {
            drop(id, Bukkit.getPlayer(id));
        }
        for (Block b : new ArrayList<>(barriers)) {
            if (b.getType() == Material.BARRIER) {
                b.setType(Material.AIR, false);
            }
        }
        barriers.clear();
    }

    // ---------------------------------------------------------------- queries

    public boolean isDowned(Player p) {
        return states.containsKey(p.getUniqueId());
    }

    public DownedState get(Player p) {
        return states.get(p.getUniqueId());
    }

    public boolean isBarrier(Block b) {
        return barriers.contains(b);
    }

    public Collection<Player> downedPlayers() {
        List<Player> out = new ArrayList<>();
        for (UUID id : states.keySet()) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                out.add(p);
            }
        }
        return out;
    }

    public boolean canBeDowned(Player p) {
        FileConfiguration c = plugin.getConfig();
        if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) {
            return false;
        }
        if (p.hasPermission("reviveme.shutdown")) {
            return false;
        }
        String world = p.getWorld().getName();
        if (c.getBoolean("enableWorldsEnable") && !c.getStringList("enableWorlds").contains(world)) {
            return false;
        }
        if (c.getBoolean("disableWorldsEnable") && c.getStringList("disableWorlds").contains(world)) {
            return false;
        }
        if (c.getBoolean("permissions.reviveVictimEnablePermission") && !p.hasPermission("reviveme.victim")) {
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- actions

    /** Put a player into the downed state. Caller must have cancelled the lethal damage. */
    public void down(Player victim, Player killer) {
        if (isDowned(victim)) {
            return;
        }
        FileConfiguration c = plugin.getConfig();
        DownedState s = new DownedState(victim.getUniqueId());
        // No death timer: a downed player only dies through /menyerah (or real damage after invulnerability).
        s.invulnLeft = Math.max(0, c.getInt("delays.invulnerabilityDelay", 30));
        s.oldWalkSpeed = victim.getWalkSpeed();
        s.oldBlindness = victim.getPotionEffect(PotionEffectType.BLINDNESS);
        states.put(victim.getUniqueId(), s);

        // A player who goes down can no longer carry anyone.
        releaseCarried(victim);
        if (victim.isInsideVehicle()) {
            victim.leaveVehicle();
        }

        victim.closeInventory();
        victim.setHealth(Math.min(1.0, maxHealth(victim)));
        victim.setFireTicks(0);
        victim.setFallDistance(0f);
        victim.setSprinting(false);
        victim.setWalkSpeed((float) Math.max(0.0, Math.min(1.0, c.getDouble("playersConfig.speed", 0.04))));

        if (killer != null) {
            killer.sendMessage(plugin.msg("shotDown.player", "<VICTIM>", victim.getName()));
            victim.sendMessage(plugin.msg("shotDown.victim", "<PLAYER>", killer.getName()));
        }
        victim.sendMessage(plugin.msg("downed"));

        applyBlindness(victim);
        updateBarrier(victim, s);
        updateHud(victim, s);
    }

    /** Revive a downed player. reviver may be null (command / console). */
    public boolean revive(Player victim, Player reviver) {
        if (!isDowned(victim)) {
            return false;
        }
        DownedState st = states.get(victim.getUniqueId());
        Player oldReviver = st != null && st.reviver != null ? Bukkit.getPlayer(st.reviver) : null;
        drop(victim.getUniqueId(), victim);
        actionBar(victim, "");
        if (oldReviver != null) {
            actionBar(oldReviver, "");
        }

        double max = maxHealth(victim);
        double cfg = plugin.getConfig().getDouble("relivedHealth", 0.5);
        double hp = cfg <= 1.0 ? max * cfg : cfg;
        victim.setHealth(Math.max(1.0, Math.min(max, hp)));
        victim.setFireTicks(0);

        if (reviver != null) {
            reviver.sendMessage(plugin.msg("revivedSuccessfully.player", "<VICTIM>", victim.getName()));
            victim.sendMessage(plugin.msg("revivedSuccessfully.victim", "<PLAYER>", reviver.getName()));
        } else {
            victim.sendMessage(plugin.msg("revivedByCommand"));
        }
        return true;
    }

    /** End the downed state and kill the player for real. */
    public void kill(Player p) {
        if (!isDowned(p)) {
            return;
        }
        drop(p.getUniqueId(), p);
        p.setHealth(0.0);
    }

    /** End the downed state without touching health (death already happening). */
    public void forget(Player p) {
        drop(p.getUniqueId(), p);
    }

    private void drop(UUID id, Player p) {
        DownedState s = states.remove(id);
        if (s == null) {
            return;
        }
        removeBarrier(s);
        if (p != null && p.isOnline()) {
            if (s.carrier != null && p.isInsideVehicle()) {
                p.leaveVehicle();
            }
            p.setWalkSpeed(s.oldWalkSpeed);
            p.removePotionEffect(PotionEffectType.GLOWING);
            p.removePotionEffect(PotionEffectType.BLINDNESS);
            if (s.oldBlindness != null) {
                p.addPotionEffect(s.oldBlindness, true);
            }
            clearTitle(p);
        }
    }

    /** Remove the title completely (no fade, nothing left on screen). */
    private static void clearTitle(Player p) {
        p.sendTitle("", "", 0, 1, 0);
        p.resetTitle();
    }

    // ---------------------------------------------------------------- blindness

    private void applyBlindness(Player p) {
        p.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, Integer.MAX_VALUE, 0, false, false, false), true);
    }

    /** Safety net: removes a leftover infinite blindness (e.g. after a crash while down). */
    public void cleanupLeftover(Player p) {
        if (isDowned(p)) {
            return;
        }
        PotionEffect e = p.getPotionEffect(PotionEffectType.BLINDNESS);
        if (e != null && e.getDuration() > 1_000_000) {
            p.removePotionEffect(PotionEffectType.BLINDNESS);
        }
    }

    // ---------------------------------------------------------------- ticking

    private void tick() {
        FileConfiguration c = plugin.getConfig();
        boolean forceDeath = c.getBoolean("EnableForceDeath", true);
        double holdTime = c.getDouble("forceDeathHoldTime", 3.0);

        for (UUID id : new ArrayList<>(states.keySet())) {
            DownedState s = states.get(id);
            Player p = Bukkit.getPlayer(id);
            if (s == null) {
                continue;
            }
            if (p == null || !p.isOnline() || p.isDead()) {
                drop(id, p);
                continue;
            }
            s.downTime += DT;
            if (s.invulnLeft > 0) {
                s.invulnLeft -= DT;
            }
            if (forceDeath && p.isSneaking()) {
                s.sneakHeld += DT;
                if (s.sneakHeld >= holdTime) {
                    kill(p);
                    continue;
                }
            } else {
                s.sneakHeld = 0;
            }
            p.setSprinting(false);
            if (!p.hasPotionEffect(PotionEffectType.BLINDNESS)) {
                applyBlindness(p);
            }
            if (s.carrier != null) {
                Player carrier = Bukkit.getPlayer(s.carrier);
                if (carrier == null || !carrier.isOnline() || carrier.isDead() || !p.isInsideVehicle()
                        || !carrier.getPassengers().contains(p)) {
                    // Carrier left / died / was teleported: the victim is no longer carried.
                    s.carrier = null;
                    if (p.isInsideVehicle()) {
                        s.allowDismount = true;
                        p.leaveVehicle();
                        s.allowDismount = false;
                    }
                }
            }
            updateBarrier(p, s);
        }

        processRevivers();

        for (UUID id : new ArrayList<>(states.keySet())) {
            DownedState s = states.get(id);
            Player p = Bukkit.getPlayer(id);
            if (s != null && p != null) {
                updateHud(p, s);
            }
        }
    }

    private void processRevivers() {
        FileConfiguration c = plugin.getConfig();
        double need = Math.max(0.5, c.getDouble("relivingTime", 10));
        double range = c.getDouble("reviveRange", 2.0);

        Set<UUID> busy = new HashSet<>();
        for (DownedState s : states.values()) {
            if (s.reviver != null) {
                busy.add(s.reviver);
            }
        }

        for (UUID id : new ArrayList<>(states.keySet())) {
            DownedState s = states.get(id);
            Player v = Bukkit.getPlayer(id);
            if (s == null || v == null) {
                continue;
            }

            if (s.reviver != null) {
                UUID oldId = s.reviver;
                Player r = Bukkit.getPlayer(oldId);
                if (validReviver(r, v, range)) {
                    s.progress += DT;
                    if (s.progress >= need) {
                        revive(v, r);
                    } else {
                        showProgress(r, v, s.progress, need);
                    }
                    continue;
                }
                busy.remove(oldId);
                if (r != null) {
                    r.sendMessage(plugin.msg("cancelReliving.player", "<VICTIM>", v.getName()));
                    actionBar(r, "");
                }
                actionBar(v, "");
                v.sendMessage(plugin.msg("cancelReliving.victim", "<PLAYER>", r != null ? r.getName() : "?"));
                s.reviver = null;
                s.progress = 0;
            }

            for (Player r : v.getWorld().getPlayers()) {
                if (busy.contains(r.getUniqueId()) || !validReviver(r, v, range)) {
                    continue;
                }
                s.reviver = r.getUniqueId();
                s.progress = 0;
                busy.add(r.getUniqueId());
                r.sendMessage(plugin.msg("reliving.player", "<VICTIM>", v.getName()));
                v.sendMessage(plugin.msg("reliving.victim", "<PLAYER>", r.getName()));
                showProgress(r, v, 0, need);
                break;
            }
        }
    }

    private boolean validReviver(Player r, Player victim, double range) {
        if (r == null || !r.isOnline() || r.isDead() || !r.isSneaking() || isDowned(r)) {
            return false;
        }
        if (r.getGameMode() == GameMode.SPECTATOR) {
            return false;
        }
        if (!r.getWorld().equals(victim.getWorld())) {
            return false;
        }
        DownedState vs = states.get(victim.getUniqueId());
        if (vs != null && r.getUniqueId().equals(vs.carrier)) {
            return false; // the carrier's shift is for putting the player down, not for reviving
        }
        if (r.getLocation().distanceSquared(victim.getLocation()) > range * range) {
            return false;
        }
        return !plugin.getConfig().getBoolean("permissions.revivePlayerEnablePermission")
                || r.hasPermission("reviveme.reviving");
    }

    // ---------------------------------------------------------------- crawl pose

    /**
     * The crawl pose is forced by an invisible barrier one block above the player's feet: the
     * standing and crouching hitboxes no longer fit, so the game puts the player in the crawl pose.
     * Passable blocks (tall grass, flowers, snow layer...) are temporarily replaced and restored.
     */
    private void updateBarrier(Player p, DownedState s) {
        if (s.carrier != null) {
            removeBarrier(s);
            return;
        }
        Block target = p.getLocation().getBlock().getRelative(BlockFace.UP);
        if (s.barrier != null) {
            if (s.barrier.equals(target) && s.barrier.getType() == Material.BARRIER) {
                return;
            }
            removeBarrier(s);
        }
        if (barriers.contains(target)) {
            return; // another downed player's barrier already forces the pose here
        }
        if (target.isEmpty() || (target.isPassable() && !target.isLiquid())) {
            s.barrierOld = target.isEmpty() ? null : target.getBlockData();
            target.setType(Material.BARRIER, false);
            s.barrier = target;
            barriers.add(target);
        }
    }

    /** Called when a downed player moves to a new block so the pose does not flicker. */
    public void refreshBarrier(Player p) {
        DownedState s = states.get(p.getUniqueId());
        if (s != null) {
            updateBarrier(p, s);
        }
    }

    private void removeBarrier(DownedState s) {
        if (s.barrier == null) {
            return;
        }
        if (s.barrier.getType() == Material.BARRIER) {
            BlockData old = s.barrierOld;
            if (old != null) {
                s.barrier.setBlockData(old, false);
            } else {
                s.barrier.setType(Material.AIR, false);
            }
        }
        barriers.remove(s.barrier);
        s.barrier = null;
        s.barrierOld = null;
    }

    // ---------------------------------------------------------------- carrying (/gendong)

    /** Nearest downed, not-yet-carried player within range of the carrier, or null. */
    public Player nearestCarryable(Player carrier, double range) {
        Player best = null;
        double bestDist = range * range;
        for (Map.Entry<UUID, DownedState> en : states.entrySet()) {
            if (en.getValue().carrier != null) {
                continue;
            }
            Player v = Bukkit.getPlayer(en.getKey());
            if (v == null || v.equals(carrier) || !v.getWorld().equals(carrier.getWorld())) {
                continue;
            }
            double d = v.getLocation().distanceSquared(carrier.getLocation());
            if (d <= bestDist) {
                bestDist = d;
                best = v;
            }
        }
        return best;
    }

    /** The downed player this player is carrying, or null. */
    public Player carriedBy(Player carrier) {
        for (Map.Entry<UUID, DownedState> en : states.entrySet()) {
            if (carrier.getUniqueId().equals(en.getValue().carrier)) {
                return Bukkit.getPlayer(en.getKey());
            }
        }
        return null;
    }

    /** Is this downed player currently being carried (dismounting must be blocked)? */
    public boolean isCarried(Player p) {
        DownedState s = states.get(p.getUniqueId());
        return s != null && s.carrier != null && !s.allowDismount;
    }

    public boolean carry(Player carrier, Player victim) {
        DownedState s = states.get(victim.getUniqueId());
        if (s == null || s.carrier != null || isDowned(carrier)) {
            return false;
        }
        if (carrier.isInsideVehicle() || victim.isInsideVehicle()) {
            return false;
        }
        removeBarrier(s);
        s.carrier = carrier.getUniqueId();
        s.reviver = null;
        s.progress = 0;
        if (!carrier.addPassenger(victim)) {
            s.carrier = null;
            return false;
        }
        return true;
    }

    public void release(Player victim) {
        DownedState s = states.get(victim.getUniqueId());
        if (s == null || s.carrier == null) {
            return;
        }
        s.carrier = null;
        if (victim.isInsideVehicle()) {
            s.allowDismount = true;
            victim.leaveVehicle();
            s.allowDismount = false;
        }
    }

    /**
     * Called when a player starts sneaking. Returns true when this was the Nth quick tap in a row
     * (config carryReleaseTaps, default 3) by a player who is carrying someone.
     */
    public boolean sneakTap(Player carrier) {
        if (carriedBy(carrier) == null) {
            taps.remove(carrier.getUniqueId());
            return false;
        }
        int need = Math.max(1, plugin.getConfig().getInt("carryReleaseTaps", 3));
        long now = System.currentTimeMillis();
        long[] t = taps.get(carrier.getUniqueId());
        if (t == null || now - t[1] > 1500L) {
            t = new long[] {0L, now};
            taps.put(carrier.getUniqueId(), t);
        }
        t[0]++;
        t[1] = now;
        if (t[0] >= need) {
            taps.remove(carrier.getUniqueId());
            return true;
        }
        return false;
    }

    /** Put down whoever this carrier is carrying; returns the player, or null if none. */
    public Player putDown(Player carrier) {
        Player v = carriedBy(carrier);
        if (v != null) {
            release(v);
            carrier.sendMessage(plugin.msg("gendong.released", "<VICTIM>", v.getName()));
            v.sendMessage(plugin.msg("gendong.releasedVictim", "<PLAYER>", carrier.getName()));
        }
        return v;
    }

    // ---------------------------------------------------------------- /teriak

    /** Downed player calls for help. Returns false (after telling the player) if on cooldown. */
    public boolean shout(Player p) {
        FileConfiguration c = plugin.getConfig();
        long cooldownMs = (long) (Math.max(0.0, c.getDouble("shout.cooldown", 60.0)) * 1000.0);
        long now = System.currentTimeMillis();
        Long last = lastShout.get(p.getUniqueId());
        if (last != null && now - last < cooldownMs) {
            long left = (long) Math.ceil((cooldownMs - (now - last)) / 1000.0);
            p.sendMessage(plugin.msg("teriak.cooldown", "<TIME>", String.valueOf(left)));
            return false;
        }
        lastShout.put(p.getUniqueId(), now);

        double radius = c.getDouble("shout.radius", 100.0);
        for (Player o : p.getWorld().getPlayers()) {
            if (o.equals(p)) {
                continue;
            }
            double d = o.getLocation().distance(p.getLocation());
            if (d <= radius) {
                o.sendMessage(plugin.msg("teriak.broadcast", "<PLAYER>", p.getName(),
                        "<DISTANCE>", String.valueOf(Math.round(d))));
            }
        }
        p.sendMessage(plugin.msg("teriak.self"));

        int ticks = Math.max(1, (int) Math.round(c.getDouble("shout.glowSeconds", 10.0) * 20.0));
        p.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, ticks, 0, false, false, false), true);
        return true;
    }

    public void forgetPlayer(Player p) {
        taps.remove(p.getUniqueId());
    }

    /** Drop everyone this player is carrying. */
    public void releaseCarried(Player carrier) {
        Player v = carriedBy(carrier);
        if (v != null) {
            release(v);
            v.sendMessage(plugin.msg("gendong.releasedVictim", "<PLAYER>", carrier.getName()));
        }
    }

    // ---------------------------------------------------------------- HUD

    private void updateHud(Player p, DownedState s) {
        FileConfiguration c = plugin.getConfig();
        double need = Math.max(0.5, c.getDouble("relivingTime", 10));
        boolean reviving = s.reviver != null;

        String status = ReviveMe.color(reviving ? "&aReviving" : "&cWaiting");

        if (c.getBoolean("info.title", true)) {
            // The title stays on screen for as long as the player is down: it is re-sent about once a
            // second (stay 3s, no fades) or immediately when its text changes. drop() removes it.
            String bar = bar(reviving ? s.progress / need : 0.0);
            String title = ReviveMe.fill(c.getString("title.title", ""), "<STATUS>", status, "<BAR>", bar);
            String subRaw = c.getString("title.subTitle", "");
            if (!subRaw.contains("<SELFREVIVE>")) {
                subRaw = subRaw + " &8| <SELFREVIVE>"; // older config.yml without the placeholder
            }
            String sub = ReviveMe.fill(subRaw, "<STATUS>", status, "<BAR>", bar,
                    "<DEATHTIME>", "", "<INVULNERABILITY>", "", "<SELFREVIVE>", selfReviveHint(s));
            s.titleAge += DT;
            String key = title + "\n" + sub;
            if (s.titleAge >= 1.0 || !key.equals(s.lastTitle)) {
                p.sendTitle(title, sub, 0, 60, 0);
                s.lastTitle = key;
                s.titleAge = 0;
            }
        }
    }

    private static String bar(double ratio) {
        return bar(ratio, 10);
    }

    private static String bar(double ratio, int total) {
        int filled = (int) Math.round(Math.max(0.0, Math.min(1.0, ratio)) * total);
        StringBuilder sb = new StringBuilder();
        sb.append(ChatColor.GREEN);
        for (int i = 0; i < filled; i++) {
            sb.append('|');
        }
        sb.append(ChatColor.GRAY);
        for (int i = filled; i < total; i++) {
            sb.append('|');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- revive progress

    private static void actionBar(Player p, String text) {
        p.spigot().sendMessage(ChatMessageType.ACTION_BAR, new TextComponent(text));
    }

    /** Shows the revive progress (bar, percent, seconds left) above the hotbar of reviver and victim. */
    private void showProgress(Player reviver, Player victim, double progress, double need) {
        double ratio = Math.max(0.0, Math.min(1.0, progress / need));
        String bar = bar(ratio, 20);
        String pct = String.valueOf((int) Math.round(ratio * 100.0));
        String left = String.valueOf((int) Math.ceil(Math.max(0.0, need - progress)));
        actionBar(reviver, plugin.msg("progress.reviver", "<VICTIM>", victim.getName(),
                "<BAR>", bar, "<PERCENT>", pct, "<TIME>", left));
        actionBar(victim, plugin.msg("progress.victim", "<PLAYER>", reviver.getName(),
                "<BAR>", bar, "<PERCENT>", pct, "<TIME>", left));
    }

    // ---------------------------------------------------------------- /pemulihanmandiri

    /** Seconds a player must stay down before /pemulihanmandiri works (config selfRevive.waitTime). */
    private double selfReviveWait() {
        return Math.max(0.0, plugin.getConfig().getDouble("selfRevive.waitTime", 3600.0));
    }

    /** Self revive. Returns 0 on success, or the seconds still to wait. Player must be downed. */
    public long selfRevive(Player p) {
        DownedState s = states.get(p.getUniqueId());
        if (s == null) {
            return 0;
        }
        double left = selfReviveWait() - s.downTime;
        if (left > 0) {
            return (long) Math.ceil(left);
        }
        revive(p, null);
        return 0;
    }

    /** Formats seconds as M:SS, or H:MM:SS from one hour up. */
    public static String formatClock(long secs) {
        long h = secs / 3600;
        long m = (secs % 3600) / 60;
        long s = secs % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }

    /** Title text: a countdown while waiting, then the command itself. */
    private String selfReviveHint(DownedState s) {
        double left = selfReviveWait() - s.downTime;
        if (left > 0) {
            return plugin.msg("pemulihanmandiri.hintWaiting", "<TIME>", formatClock((long) Math.ceil(left)));
        }
        return plugin.msg("pemulihanmandiri.hintReady");
    }

    private static double maxHealth(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        return a != null ? a.getValue() : 20.0;
    }
}
