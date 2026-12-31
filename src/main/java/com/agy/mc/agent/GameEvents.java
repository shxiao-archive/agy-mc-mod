package com.agy.mc.agent;

import com.agy.mc.AgyTerminalMod;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Watches the game and writes what matters to a player into the event feed. */
public final class GameEvents {
    private static final int HOSTILE_RANGE = 12;
    private static final int HOSTILE_REPEAT_TICKS = 20 * 20;
    private static final float LOW_HEALTH = 8.0f;
    /** Once the agent knows about an attack, it may need this long for a tool that deals with it, such as walking away. */
    private static final int ATTACK_REPEAT_TICKS = 20 * 15;

    private static final class Watch {
        float damage;
        String damageCause = "";
        boolean lowHealth;
        int nextHostileTick;
        int nextAttackInterrupt;
    }

    private static final Map<UUID, Watch> WATCHES = new HashMap<>();

    private GameEvents() {}

    /** The feed exists only while a server runs, so the listeners look it up each time. */
    public static void register() {
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, taken, blocked) -> {
            if (entity instanceof ServerPlayer player && taken > 0 && isWatched(player)) {
                Watch watch = watch(player);
                watch.damage += taken;
                watch.damageCause = cause(source);
                if (player.getHealth() <= LOW_HEALTH && !watch.lowHealth) {
                    interrupt(player, "low_health", source);
                } else if (source.getEntity() instanceof LivingEntity attacker && attacker != player
                        && player.level().getServer().getTickCount() >= watch.nextAttackInterrupt) {
                    interrupt(player, "under_attack", source);
                }
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer player && isWatched(player)) {
                add(player, "died", "Killed by " + cause(source) + " at " + player.blockPosition().toShortString(), true);
                interrupt(player, "died", source);
                WATCHES.remove(player.getUUID());
            }
        });
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, type) -> onChat(sender, message.signedContent()));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 20 == 0) {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    update(player);
                }
            }
        });
    }

    /** Writes down now what would otherwise wait for the next look, once a second. */
    public static void update(ServerPlayer player) {
        if (player.isAlive() && isWatched(player)) checkPlayer(player.level().getServer(), player);
    }

    /** Ends the long tools that keep the agent from noticing what happens to the player. */
    private static void interrupt(ServerPlayer player, String reason, DamageSource source) {
        JsonObject emergency = new JsonObject();
        emergency.addProperty("interrupted", reason);
        if (source.getEntity() != null && source.getEntity() != player) {
            Entity mob = source.getEntity();
            JsonObject attacker = new JsonObject();
            attacker.addProperty("type", typeOf(mob));
            if (mob instanceof ServerPlayer other) attacker.addProperty("name", other.getName().getString());
            attacker.addProperty("distance", Math.round(mob.distanceTo(player) * 10) / 10.0);
            attacker.addProperty("x", mob.getBlockX());
            attacker.addProperty("y", mob.getBlockY());
            attacker.addProperty("z", mob.getBlockZ());
            emergency.add("attacker", attacker);
        } else {
            emergency.addProperty("cause", source.getMsgId());
        }
        if (AgyTerminalMod.getCalls().interrupt(player.getUUID(), emergency)) {
            watch(player).nextAttackInterrupt = player.level().getServer().getTickCount() + ATTACK_REPEAT_TICKS;
        }
    }

    /** Comes with the next tool answer, because an agent that only sees its walk end would start the next one. */
    public static void onStopKey(ServerPlayer player) {
        if (isWatched(player)) {
            add(player, "player_stop", "The player pressed the stop key. Do nothing more with their character until they ask for it.", false);
        }
    }

    public static void forget(UUID player) {
        WATCHES.remove(player);
    }

    /** Skips players who cannot use agy, such as Carpet bots and vanilla clients. */
    private static boolean isWatched(ServerPlayer player) {
        return AgyTerminalMod.getEvents() != null && ClientLink.supports(player);
    }

    private static Watch watch(ServerPlayer player) {
        return WATCHES.computeIfAbsent(player.getUUID(), k -> new Watch());
    }

    private static void add(ServerPlayer player, String type, String text, boolean push) {
        AgyTerminalMod.getEvents().add(player.getUUID(), type, text, push);
    }

    private static void checkPlayer(MinecraftServer server, ServerPlayer player) {
        Watch watch = watch(player);
        String health = String.format(Locale.ROOT, "%.1f/%.0f", player.getHealth(), player.getMaxHealth());
        if (watch.damage > 0) {
            add(player, "damaged", String.format(Locale.ROOT, "Took %.1f damage from %s, health %s", watch.damage, watch.damageCause, health), true);
            watch.damage = 0;
        }
        if (player.getHealth() <= LOW_HEALTH && !watch.lowHealth) {
            watch.lowHealth = true;
            add(player, "low_health", "Health is " + health + ", food " + player.getFoodData().getFoodLevel() + "/20", true);
        } else if (player.getHealth() > LOW_HEALTH + 4) {
            watch.lowHealth = false;
        }
        if (server.getTickCount() >= watch.nextHostileTick) {
            List<Mob> hunters = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(HOSTILE_RANGE),
                    mob -> mob instanceof Enemy && mob.isAlive() && mob.getTarget() == player);
            if (!hunters.isEmpty()) {
                watch.nextHostileTick = server.getTickCount() + HOSTILE_REPEAT_TICKS;
                Mob nearest = hunters.stream().min((a, b) -> Double.compare(a.distanceToSqr(player), b.distanceToSqr(player))).get();
                add(player, "hostile_nearby", hunters.size() + " hostile mob(s) hunting you, nearest " + typeOf(nearest) + " at "
                        + Math.round(nearest.distanceTo(player)) + " blocks", true);
            }
        }
    }

    /** Players reach the agent with "@agy ..."; only the owner's words may be typed into their terminal. */
    private static void onChat(ServerPlayer sender, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        boolean forAgent = lower.contains("@agy");
        if (forAgent && isWatched(sender)) {
            add(sender, "owner_message", text.replaceFirst("(?i)@agy[,:]?\\s*", ""), true);
        }
        for (ServerPlayer player : sender.level().getServer().getPlayerList().getPlayers()) {
            String name = player.getName().getString();
            if (player != sender && isWatched(player) && (forAgent || lower.contains(name.toLowerCase(Locale.ROOT)))) {
                add(player, "chat_mention", sender.getName().getString() + " (another player, not your user) said: " + text, false);
            }
        }
    }

    /** Type ids only: a name tag is text that another player chose. */
    private static String cause(DamageSource source) {
        Entity attacker = source.getEntity();
        return attacker instanceof ServerPlayer player ? "player " + player.getName().getString()
                : attacker != null ? typeOf(attacker) : source.getMsgId();
    }

    private static String typeOf(Entity entity) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
    }
}
