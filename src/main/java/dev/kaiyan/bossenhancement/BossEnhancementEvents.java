package dev.kaiyan.bossenhancement;

import com.github.L_Ender.cataclysm.entity.AnimationMonster.BossMonsters.Ender_Guardian_Entity;
import com.github.L_Ender.cataclysm.entity.InternalAnimationMonster.IABossMonsters.NewNetherite_Monstrosity.Netherite_Monstrosity_Entity;
import com.github.L_Ender.cataclysm.entity.projectile.Death_Laser_Beam_Entity;
import com.github.L_Ender.cataclysm.init.ModEntities;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.living.LivingEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side encounter controller. State is deliberately runtime-only:
 * unloading a boss resets its enhanced-pattern sequence as requested.
 */
public final class BossEnhancementEvents {
    public static final String ENABLE_TAG = "CataclysmEnhanced";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Set<UUID> DETECTION_LOGGED = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> ENTITY_LOGGED = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Encounter> ENCOUNTERS = new ConcurrentHashMap<>();
    private static final UUID RAGE_SPEED_ID = UUID.fromString("e54a3e8b-2b4d-4c38-93e6-5b2d8e22b001");
    private static final UUID RAGE_ATTACK_ID = UUID.fromString("e54a3e8b-2b4d-4c38-93e6-5b2d8e22b002");
    private static final Random RANDOM = new Random();

    private static final class Encounter {
        final boolean netherite;
        int pattern = -1;
        int tick;
        int cooldown = 0;
        int lastPattern = -1;
        boolean lastStand;
        boolean enraged;
        boolean frozenBefore;
        Encounter(boolean netherite) { this.netherite = netherite; }
    }

    @SubscribeEvent
    public void onLivingTick(LivingEvent.LivingTickEvent event) {
        LivingEntity living = event.getEntity();
        if (!(living.level() instanceof ServerLevel level)) return;
        boolean netherite = living instanceof Netherite_Monstrosity_Entity;
        boolean guardian = living instanceof Ender_Guardian_Entity;
        if (!netherite && !guardian) return;
        if (ENTITY_LOGGED.add(living.getUUID())) {
            LOGGER.info("[BossEnhancement] Boss entity detected: type={}, class={}, uuid={}", living.getType(), living.getClass().getName(), living.getUUID());
        }

        // The agreed summon syntax places CataclysmEnhanced:1b at the entity root.
        if (!rootTagEnabled(living)) {
            if (ENTITY_LOGGED.contains(living.getUUID()) && living.tickCount % 100 == 0) {
                LOGGER.info("[BossEnhancement] Enhancement tag missing: type={}, tags={}", living.getType(), living.getTags());
            }
            ENCOUNTERS.remove(living.getUUID());
            return;
        }
        if (living.isDeadOrDying()) {
            cleanup(living, null);
            return;
        }

        Encounter state = ENCOUNTERS.computeIfAbsent(living.getUUID(), id -> new Encounter(netherite));
        ServerPlayer target = nearestPlayer(level, living, 40.0);
        if (target == null) {
            abortPattern(living, state);
            state.cooldown = 40;
            return;
        }

        double ratio = living.getHealth() / Math.max(1.0F, living.getMaxHealth());
        if (living.tickCount % 100 == 0) {
            LOGGER.info("[BossEnhancement] Tagged boss active: type={}, health={}/{}, ratio={}, target={}, pattern={}, cooldown={}", living.getType(), living.getHealth(), living.getMaxHealth(), ratio, target.getName().getString(), state.pattern, state.cooldown);
        }
        if (netherite && ratio <= 0.50) applyRage(living, state);

        // Netherite Monstrosity's 50% threshold is a permanent buff, not an attack slot.
        if (!state.lastStand && guardian && ratio <= 0.10) {
            state.lastStand = true;
            if (state.pattern < 0) beginPattern(living, state, 5);
        }

        if (state.pattern < 0) {
            if (ratio > 0.90) return;
            if (state.cooldown-- <= 0) {
                int count = netherite ? 5 : 5;
                int next = choosePattern(count, state.lastPattern);
                beginPattern(living, state, next);
            }
            return;
        }

        state.tick++;
        if (state.lastStand && guardian && state.pattern != 5 && state.tick > 1) {
            // The active normal pattern is allowed to complete; its end handler enters final phase.
        }
        if (netherite) tickNetherite(level, living, target, state);
        else tickGuardian(level, living, target, state);
    }

    /**
     * Forge does not preserve arbitrary unknown root-level summon NBT on Entity.
     * Supported opt-in forms are ForgeData (Entity#getPersistentData) and the
     * vanilla Tags list. Keep the legacy root read as a best-effort fallback
     * for entities/mod versions that explicitly retain the custom key.
     */
    private static boolean rootTagEnabled(LivingEntity entity) {
        boolean enabled = false;
        try {
            CompoundTag persistent = entity.getPersistentData();
            enabled = persistent.getBoolean(ENABLE_TAG);
            if (!enabled) enabled = entity.getTags().contains(ENABLE_TAG);
            if (!enabled) {
                CompoundTag saved = entity.saveWithoutId(new CompoundTag());
                enabled = saved.getBoolean(ENABLE_TAG);
            }
        } catch (Throwable error) {
            LOGGER.warn("[BossEnhancement] Failed to inspect enhancement tag for {}", entity.getType(), error);
            return false;
        }
        if (enabled && DETECTION_LOGGED.add(entity.getUUID())) {
            LOGGER.info("[BossEnhancement] Enhanced boss tag detected: type={}, uuid={}", entity.getType(), entity.getUUID());
        }
        return enabled;
    }

    private static void applyRage(LivingEntity boss, Encounter state) {
        if (!state.enraged) {
            state.enraged = true;
            boss.getPersistentData().putBoolean("CataclysmRage", true);
            AttributeInstance speed = boss.getAttribute(Attributes.MOVEMENT_SPEED);
            if (speed != null && speed.getModifier(RAGE_SPEED_ID) == null) {
                speed.addTransientModifier(new AttributeModifier(RAGE_SPEED_ID,
                        "Cataclysm enhanced rage speed", 0.20,
                        AttributeModifier.Operation.MULTIPLY_TOTAL));
            }
            // Some Cataclysm entity attribute sets expose attack speed; apply the bonus when present.
            AttributeInstance attackSpeed = boss.getAttributes().getInstance(Attributes.ATTACK_SPEED);
            if (attackSpeed != null && attackSpeed.getModifier(RAGE_ATTACK_ID) == null) {
                attackSpeed.addTransientModifier(new AttributeModifier(RAGE_ATTACK_ID,
                        "Cataclysm enhanced rage attack speed", 0.20,
                        AttributeModifier.Operation.MULTIPLY_TOTAL));
            }
        }
        if (boss.level() instanceof ServerLevel level && boss.tickCount % 5 == 0) {
            level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, boss.getX(), boss.getY() + 1.0,
                    boss.getZ(), 5, 1.0, 0.8, 1.0, 0.015);
        }
    }

    private static int choosePattern(int count, int previous) {
        if (count <= 1) return 0;
        if (previous < 0) return RANDOM.nextInt(count);
        int chosen = RANDOM.nextInt(count - 1);
        if (chosen >= previous) chosen++;
        return chosen;
    }

    private static void beginPattern(LivingEntity boss, Encounter s, int pattern) {
        s.pattern = pattern;
        LOGGER.info("[BossEnhancement] Starting enhanced pattern: boss={}, pattern={}", boss.getType(), pattern);
        s.tick = 0;
        s.lastPattern = pattern;
        s.frozenBefore = boss instanceof Mob mob && mob.isNoAi();
        if (boss instanceof Netherite_Monstrosity_Entity netherite) {
            if (pattern == 0 || pattern == 1) netherite.setAttackState(3);
            else if (pattern == 2 || pattern == 4) netherite.setAttackState(10);
            else if (pattern == 3) netherite.setAttackState(7);
        }
        if (boss instanceof Mob mob && (boss instanceof Netherite_Monstrosity_Entity || isConcentrationPattern(boss, pattern))) {
            mob.setNoAi(true);
        }
        if (boss instanceof Mob mob && isConcentrationPattern(boss, pattern)) {
            mob.setNoAi(true);
            int resistanceTicks = pattern == 5 ? 550 : 220;
            boss.addEffect(new MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, resistanceTicks, 2, false, false));
        }
    }

    private static void endPattern(LivingEntity boss, Encounter s) {
        boolean wasFinalStand = boss instanceof Ender_Guardian_Entity && s.pattern == 5;
        if (boss instanceof Netherite_Monstrosity_Entity netherite) netherite.setAttackState(0);
        if (boss instanceof Mob mob && (boss instanceof Netherite_Monstrosity_Entity || isConcentrationPattern(boss, s.pattern))) mob.setNoAi(s.frozenBefore);
        s.pattern = -1;
        s.tick = 0;
        if (s.lastStand && boss instanceof Ender_Guardian_Entity && !wasFinalStand) {
            // Final sequence is launched immediately after the current normal pattern.
            s.pattern = 5;
            s.tick = 0;
            s.frozenBefore = boss instanceof Mob mob && mob.isNoAi();
            if (boss instanceof Mob mob) mob.setNoAi(true);
            return;
        }
        if (wasFinalStand) s.lastStand = false;
        int base = wasFinalStand ? 0 : 200 + RANDOM.nextInt(201);
        s.cooldown = s.enraged ? (int)(base * 0.5) : base;
    }

    private static void tickNetherite(ServerLevel level, LivingEntity boss, ServerPlayer target, Encounter s) {
        switch (s.pattern) {
            case 0 -> { // 16 crossed lava shots, shown as warning lines before each volley
                if (s.tick <= 30) drawRadial(level, boss, 8, 15, ParticleTypes.FLAME, 0);
                if (s.tick >= 40 && s.tick <= 70) drawRadial(level, boss, 8, 15, ParticleTypes.FLAME, Math.PI / 8);
                if (s.tick == 30) radialBurst(level, boss, 8, 15, 1.5, ParticleTypes.LAVA, 0);
                if (s.tick == 70) radialBurst(level, boss, 8, 15, 1.5, ParticleTypes.LAVA, Math.PI / 8);
                if (s.tick >= 100) endPattern(boss, s);
            }
            case 1 -> { // Six random pillars and one snapshot at the target's position
                if (s.tick <= 30) {
                    circle(level, target.position(), 2.2, ParticleTypes.FLAME, 28);
                    if (s.tick == 1) {
                        sTargetPoint.put(boss.getUUID(), target.position());
                        for (int i = 0; i < 6; i++) {
                            double a = RANDOM.nextDouble() * Math.PI * 2;
                            double r = 3 + RANDOM.nextDouble() * 8;
                            Vec3 p = boss.position().add(Math.cos(a) * r, 0, Math.sin(a) * r);
                            sPillarPoints.computeIfAbsent(boss.getUUID(), k -> new ArrayList<>()).add(p);
                        }
                    }
                }
                if (s.tick == 30) {
                    Vec3 locked = sTargetPoint.getOrDefault(boss.getUUID(), target.position());
                    strikePillar(level, boss, locked, 1.5);
                    for (Vec3 p : sPillarPoints.getOrDefault(boss.getUUID(), List.of())) strikePillar(level, boss, p, 1.5);
                }
                if (s.tick >= 90) { sTargetPoint.remove(boss.getUUID()); sPillarPoints.remove(boss.getUUID()); endPattern(boss, s); }
            }
            case 2 -> { // Ten sequential aimed fire bursts
                if (s.tick <= 60) circle(level, boss.position().add(0, 1, 0), 1.5, ParticleTypes.FLAME, 18);
                if (s.tick > 60 && (s.tick - 60) % 10 == 0 && s.tick <= 160) {
                    Vec3 start = boss.position().add(0, 1.5, 0);
                    Vec3 end = target.position().add(0, 0.8, 0);
                    drawSegment(level, start, end, ParticleTypes.FLAME, 18);
                    if (target.distanceTo(boss) <= 24) hurt(target, boss, 1.5, 3);
                }
                if (s.tick >= 165) endPattern(boss, s);
            }
            case 3 -> { // Straight charge
                if (s.tick <= 60) drawFacingLine(level, boss, 15, ParticleTypes.FLAME);
                if (s.tick == 60) {
                    Vec3 dir = boss.getLookAngle().normalize();
                    Vec3 start = boss.position();
                    Vec3 end = start.add(dir.scale(15));
                    drawSegment(level, start, end, ParticleTypes.FLAME, 45);
                    for (ServerPlayer p : players(level, boss, 18)) {
                        if (distanceToSegment(p.position(), start, end) < 1.8) {
                            hurt(p, boss, 1.5, 0);
                            p.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, 60, 4));
                        }
                    }
                    boss.setDeltaMovement(dir.scale(1.5));
                }
                if (s.tick >= 85) endPattern(boss, s);
            }
            case 4 -> { // Flame focus: Cataclysm's native Death Laser beam entity
                // Keep the existing flare-shot pose as the charging animation.
                if (s.tick == 1) {
                    boss.addEffect(new MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, 220, 2, false, false));
                    if (boss instanceof Netherite_Monstrosity_Entity monstrosity) monstrosity.setAttackState(10);
                }
                // Fire at the release point, from the upper body. The native entity owns
                // the visible beam renderer; custom damage is applied at 0.5 second intervals.
                if (s.tick == 50 && !level.isClientSide) {
                    float yaw = (float)((boss.yHeadRot + 90.0F) * Math.PI / 180.0F);
                    float pitch = (float)(-boss.getXRot() * Math.PI / 180.0F);
                    Vec3 direction = new Vec3(-Math.sin(yaw) * Math.cos(pitch),
                            Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch)).normalize();
                    DEATH_LASER_DIRECTIONS.put(boss.getUUID(), direction);
                    Death_Laser_Beam_Entity beam = new Death_Laser_Beam_Entity(
                            ModEntities.DEATH_LASER_BEAM.get(), level, boss,
                            boss.getX(), boss.getY() + 2.9, boss.getZ(),
                            yaw, pitch, 100, 0.0F, 0.0F);
                    beam.setFire(false);
                    level.addFreshEntity(beam);
                    ACTIVE_DEATH_LASERS.put(boss.getUUID(), beam);
                    LOGGER.info("[BossEnhancement] Native death laser spawned for {}", boss.getUUID());
                }
                // The native entity renders for its full duration. Match damage to its
                // 30-block ray and avoid the entity's per-tick damage by setting it to zero.
                if (s.tick >= 70 && s.tick <= 170 && s.tick % 10 == 0) {
                    Vec3 direction = DEATH_LASER_DIRECTIONS.get(boss.getUUID());
                    if (direction != null) {
                        Vec3 start = boss.position().add(0, 2.9, 0);
                        Vec3 end = start.add(direction.scale(30.0));
                        for (ServerPlayer p : players(level, boss, 32)) {
                            if (distanceToSegment(p.position().add(0, 0.9, 0), start, end) <= 1.25) {
                                hurt(p, boss, 0.5, 0);
                            }
                        }
                    }
                }
                if (s.tick >= 190) {
                    stopDeathLaser(boss);
                    endPattern(boss, s);
                }
            }
            case 5 -> { // Monstrosity rage: one-time permanent speed increase; pattern cycle resumes
                if (s.tick >= 1) { s.pattern = -1; s.cooldown = 120; }
            }
        }
    }

    private static void tickGuardian(ServerLevel level, LivingEntity boss, ServerPlayer target, Encounter s) {
        switch (s.pattern) {
            case 0 -> { // Teleport strike: position behind target, warn, then slam
                if (s.tick == 1) {
                    Vec3 behind = target.position().subtract(target.getLookAngle().normalize().scale(2.5));
                    boss.teleportTo(behind.x, behind.y, behind.z);
                }
                if (s.tick <= 20) circle(level, target.position(), 3, ParticleTypes.PORTAL, 36);
                if (s.tick == 20) areaDamage(level, boss, target.position(), 3, 2.0, 1.0);
                if (s.tick >= 50) endPattern(boss, s);
            }
            case 1 -> { // Dimensional collapse
                if (s.tick == 1) boss.addEffect(new MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, 140, 2, false, false));
                if (s.tick <= 120) {
                    for (ServerPlayer p : players(level, boss, 30)) {
                        Vec3 pull = boss.position().subtract(p.position()).normalize().scale(0.08);
                        p.setDeltaMovement(p.getDeltaMovement().add(pull));
                    }
                    ring(level, boss.position(), 7, ParticleTypes.REVERSE_PORTAL, 45);
                }
                if (s.tick == 120) areaDamage(level, boss, boss.position(), 7, 4.0, 3.0);
                if (s.tick >= 145) endPattern(boss, s);
            }
            case 2 -> { // Five sequential void zones
                if (s.tick <= 100 && s.tick % 20 == 1) {
                    for (ServerPlayer p : players(level, boss, 24)) {
                        circle(level, p.position(), 2.0, ParticleTypes.PORTAL, 24);
                    }
                }
                if (s.tick <= 100 && s.tick % 20 == 0) {
                    for (ServerPlayer p : players(level, boss, 24)) {
                        if (p.distanceTo(boss) < 24) hurt(p, boss, 0.3, 0);
                    }
                }
                if (s.tick >= 125) endPattern(boss, s);
            }
            case 3 -> { // Void beam, slowly follows target
                if (s.tick <= 40) drawFacingLine(level, boss, 30, ParticleTypes.PORTAL);
                if (s.tick >= 40 && s.tick <= 140) {
                    Vec3 start = boss.position().add(0, 1.4, 0);
                    Vec3 end = target.position().add(0, 0.8, 0);
                    drawSegment(level, start, end, ParticleTypes.END_ROD, 30);
                    if (s.tick % 10 == 0 && distanceToSegment(target.position(), start, end) < 1.4) hurt(target, boss, 3.0, 0);
                }
                if (s.tick >= 145) endPattern(boss, s);
            }
            case 4 -> { // Gravity reversal; crouching players are safe
                if (s.tick == 1) level.players().stream().filter(p -> p.distanceTo(boss) <= 30)
                        .forEach(p -> p.displayClientMessage(net.minecraft.network.chat.Component.literal("보스가 중력 역전을 사용합니다. 웅크리세요!"), true));
                if (s.tick == 30) {
                    for (ServerPlayer p : players(level, boss, 30)) {
                        if (!p.isCrouching()) {
                            p.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 40, 1));
                            p.addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING, 80, 0));
                        }
                    }
                }
                if (s.tick == 90) {
                    for (ServerPlayer p : players(level, boss, 30)) if (!p.isCrouching()) hurt(p, boss, 3.0, 0);
                }
                if (s.tick >= 110) endPattern(boss, s);
            }
            case 5 -> { // Last stand: twenty independently warned beams
                if (s.tick == 1) boss.addEffect(new MobEffectInstance(MobEffects.DAMAGE_RESISTANCE, 600, 2, false, false));
                int beam = (s.tick - 1) / 26;
                int phase = (s.tick - 1) % 26;
                if (beam < 20) {
                    Vec3 direction = directionForBeam(boss.getUUID(), beam);
                    Vec3 start = boss.position().add(0, 1.2, 0);
                    Vec3 end = start.add(direction.scale(24));
                    if (phase < 20) drawSegment(level, start, end, ParticleTypes.PORTAL, 28);
                    if (phase == 20) {
                        drawSegment(level, start, end, ParticleTypes.END_ROD, 40);
                        for (ServerPlayer p : players(level, boss, 26)) {
                            if (distanceToSegment(p.position(), start, end) < 1.5) hurt(p, boss, 3.0, 0);
                        }
                    }
                } else {
                    endPattern(boss, s);
                }
            }
        }
    }

    private static final Map<UUID, Vec3> sTargetPoint = new ConcurrentHashMap<>();
    private static final Map<UUID, List<Vec3>> sPillarPoints = new ConcurrentHashMap<>();
    private static final Map<UUID, Death_Laser_Beam_Entity> ACTIVE_DEATH_LASERS = new ConcurrentHashMap<>();
    private static final Map<UUID, Vec3> DEATH_LASER_DIRECTIONS = new ConcurrentHashMap<>();
    private static final Map<String, Vec3> BEAM_DIRECTIONS = new ConcurrentHashMap<>();
    private static Vec3 directionForBeam(UUID id, int index) {
        return BEAM_DIRECTIONS.computeIfAbsent(id + ":" + index, k -> {
            double a = RANDOM.nextDouble() * Math.PI * 2;
            double y = (RANDOM.nextDouble() - 0.5) * 0.5;
            return new Vec3(Math.cos(a), y, Math.sin(a)).normalize();
        });
    }

    private static ServerPlayer nearestPlayer(ServerLevel level, LivingEntity boss, double range) {
        return level.players().stream().filter(p -> p.isAlive() && !p.isSpectator() && p.distanceTo(boss) <= range)
                .min(Comparator.comparingDouble(p -> p.distanceToSqr(boss))).orElse(null);
    }
    private static List<ServerPlayer> players(ServerLevel level, LivingEntity boss, double range) {
        return level.players().stream().filter(p -> p.isAlive() && !p.isSpectator() && p.distanceTo(boss) <= range).toList();
    }
    private static void hurt(ServerPlayer player, LivingEntity boss, double multiplier, double knockback) {
        double base = boss.getAttributeValue(Attributes.ATTACK_DAMAGE);
        if (base <= 0) base = 8.0;
        player.hurt(boss.damageSources().mobAttack(boss), (float)(base * multiplier));
        if (knockback > 0) {
            Vec3 push = player.position().subtract(boss.position()).normalize().scale(knockback);
            player.push(push.x, 0.25, push.z);
        }
    }
    private static void areaDamage(ServerLevel level, LivingEntity boss, Vec3 center, double radius, double multiplier, double knockback) {
        for (ServerPlayer p : players(level, boss, radius + 1)) {
            if (p.position().distanceTo(center) <= radius) hurt(p, boss, multiplier, knockback);
        }
    }
    private static void strikePillar(ServerLevel level, LivingEntity boss, Vec3 point, double multiplier) {
        circle(level, point, 2.2, ParticleTypes.FLAME, 40);
        for (ServerPlayer p : players(level, boss, 22)) {
            if (p.position().distanceTo(point) <= 2.2) hurt(p, boss, multiplier, 0);
        }
        level.sendParticles(ParticleTypes.LAVA, point.x, point.y + 1, point.z, 30, 0.7, 1.2, 0.7, 0.04);
    }
    private static void drawRadial(ServerLevel level, LivingEntity boss, int count, double length, ParticleOptions particle, double offset) {
        for (int i = 0; i < count; i++) {
            double a = Math.PI * 2 * i / count + offset;
            Vec3 end = boss.position().add(Math.cos(a) * length, 0.2, Math.sin(a) * length);
            drawSegment(level, boss.position().add(0, 0.3, 0), end, particle, 12);
        }
    }
    private static void radialBurst(ServerLevel level, LivingEntity boss, int count, double length, double damage, ParticleOptions particle, double offset) {
        for (int i = 0; i < count; i++) {
            double a = Math.PI * 2 * i / count + offset;
            Vec3 dir = new Vec3(Math.cos(a), 0, Math.sin(a));
            Vec3 end = boss.position().add(dir.scale(length));
            drawSegment(level, boss.position().add(0, 0.5, 0), end, particle, 28);
            for (ServerPlayer p : players(level, boss, length + 1)) {
                if (distanceToSegment(p.position(), boss.position(), end) < 1.0) hurt(p, boss, damage, 0);
            }
        }
    }
    private static void drawFacingLine(ServerLevel level, LivingEntity boss, double length, ParticleOptions particle) {
        drawSegment(level, boss.position().add(0, 0.4, 0), boss.position().add(boss.getLookAngle().normalize().scale(length)), particle, 32);
    }
    private static void drawSegment(ServerLevel level, Vec3 start, Vec3 end, ParticleOptions particle, int samples) {
        for (int i = 0; i <= samples; i++) {
            Vec3 p = start.lerp(end, i / (double)samples);
            level.sendParticles(particle, p.x, p.y, p.z, 1, 0.04, 0.04, 0.04, 0.01);
        }
    }
    private static void circle(ServerLevel level, Vec3 center, double radius, ParticleOptions particle, int points) {
        for (int i = 0; i < points; i++) {
            double a = Math.PI * 2 * i / points;
            level.sendParticles(particle, center.x + Math.cos(a) * radius, center.y + 0.1, center.z + Math.sin(a) * radius, 1, 0, 0, 0, 0);
        }
    }
    private static void ring(ServerLevel level, Vec3 center, double radius, ParticleOptions particle, int points) {
        circle(level, center, radius, particle, points);
    }
    private static double distanceToSegment(Vec3 point, Vec3 start, Vec3 end) {
        Vec3 line = end.subtract(start);
        double length = line.lengthSqr();
        if (length < 1.0E-7) return point.distanceTo(start);
        double t = Math.max(0, Math.min(1, point.subtract(start).dot(line) / length));
        return point.distanceTo(start.add(line.scale(t)));
    }

    private static boolean isConcentrationPattern(LivingEntity boss, int pattern) {
        if (boss instanceof Netherite_Monstrosity_Entity) return pattern == 4;
        if (boss instanceof Ender_Guardian_Entity) return pattern == 1 || pattern == 2 || pattern == 5;
        return false;
    }

    private static void stopDeathLaser(LivingEntity boss) {
        Death_Laser_Beam_Entity beam = ACTIVE_DEATH_LASERS.remove(boss.getUUID());
        if (beam != null && !beam.isRemoved()) {
            beam.on = false;
        }
        DEATH_LASER_DIRECTIONS.remove(boss.getUUID());
    }

    private static void abortPattern(LivingEntity boss, Encounter s) {
        if (s.pattern >= 0 && boss instanceof Mob mob && isConcentrationPattern(boss, s.pattern)) {
            mob.setNoAi(s.frozenBefore);
        }
        s.pattern = -1;
        s.tick = 0;
        s.lastPattern = -1;
        s.lastStand = false;
        sPillarPoints.remove(boss.getUUID());
        sTargetPoint.remove(boss.getUUID());
        stopDeathLaser(boss);
        BEAM_DIRECTIONS.keySet().removeIf(k -> k.startsWith(boss.getUUID().toString() + ":"));
    }

    private static void cleanup(LivingEntity boss, Encounter state) {
        ENCOUNTERS.remove(boss.getUUID());
        sTargetPoint.remove(boss.getUUID());
        sPillarPoints.remove(boss.getUUID());
        stopDeathLaser(boss);
        BEAM_DIRECTIONS.keySet().removeIf(k -> k.startsWith(boss.getUUID().toString() + ":"));
        if (state != null && boss instanceof Mob mob) mob.setNoAi(state.frozenBefore);
    }

    @SubscribeEvent
    public void onDeath(LivingDeathEvent event) {
        if (event.getEntity() instanceof Netherite_Monstrosity_Entity || event.getEntity() instanceof Ender_Guardian_Entity) {
            cleanup(event.getEntity(), ENCOUNTERS.get(event.getEntity().getUUID()));
        }
    }

    @SubscribeEvent
    public void onLeaveLevel(EntityLeaveLevelEvent event) {
        if (event.getEntity() instanceof Netherite_Monstrosity_Entity || event.getEntity() instanceof Ender_Guardian_Entity) {
            cleanup((LivingEntity)event.getEntity(), ENCOUNTERS.get(event.getEntity().getUUID()));
        }
    }
}
