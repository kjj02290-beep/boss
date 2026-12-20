package dev.kaiyan.bossenhancement;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;

@Mod(BossEnhancementMod.MOD_ID)
public final class BossEnhancementMod {
    public static final String MOD_ID = "bossenhancement";

    public BossEnhancementMod() {
        MinecraftForge.EVENT_BUS.register(new BossEnhancementEvents());
    }
}
