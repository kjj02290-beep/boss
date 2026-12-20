package dev.kaiyan.bossenhancement;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.event.entity.living.LivingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public final class BossEnhancementEvents {
    public static final String ENABLE_TAG = "CataclysmEnhanced";

    @SubscribeEvent
    public void onLivingTick(LivingEvent.LivingTickEvent event) {
        LivingEntity entity = event.getEntity();
        if (entity.level().isClientSide || !isEnabled(entity)) {
            return;
        }

        // Pattern scheduling and attack execution will be added after entity integration.
    }

    private boolean isEnabled(LivingEntity entity) {
        CompoundTag saved = entity.saveWithoutId(new CompoundTag());
        return saved.getBoolean(ENABLE_TAG);
    }
}
