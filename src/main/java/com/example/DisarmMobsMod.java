package com.example;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.monster.CrossbowAttackMob;
import net.minecraft.world.item.ItemStack;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * ماد Disarm Mobs - برداشتن سلاح و آیتم از دست ماب‌های بازی با کلید اختصاصی قابل تغییر (نسخه 26.3 فابریک)
 * بدون استفاده از کلیک راست (سازگار کامل با ماد Carry On و سایر مادها)
 */
public class DisarmMobsMod implements ModInitializer {

    public static final String MOD_ID = "disarmmobs";
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("disarmmobs.properties");

    // وضعیت فعال بودن ماد و درصد شانس برداشتن آیتم (پیش‌فرض: ۱۰۰٪ تضمینی)
    private static volatile boolean modEnabled = true;
    private static volatile int disarmChance = 100;

    // جلوگیری از برداشتن دوباره آیتم توسط ماب از روی زمین هنگام پر بودن اینونتوری بازیکن
    private static final Map<UUID, Integer> LOOT_LOCK_TICKS = new HashMap<>();

    /**
     * پکت ارتباطی کلاینت به سرور برای ارسال شناسه ماب هدف هنگام فشردن کلید میانبر
     */
    public record DisarmMobPayload(int entityId) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<DisarmMobPayload> TYPE =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(MOD_ID, "disarm_mob"));

        public static final StreamCodec<FriendlyByteBuf, DisarmMobPayload> CODEC = StreamCodec.of(
                (buf, payload) -> buf.writeVarInt(payload.entityId()),
                buf -> new DisarmMobPayload(buf.readVarInt())
        );

        @Override
        public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    @Override
    public void onInitialize() {
        loadConfig();

        // ثبت نوع پکت شبکه در Fabric 26.3
        PayloadTypeRegistry.serverboundPlay().register(DisarmMobPayload.TYPE, DisarmMobPayload.CODEC);

        // دریافت درخواست از کلاینت هنگام فشردن کلید میانبر روی ماب
        ServerPlayNetworking.registerGlobalReceiver(DisarmMobPayload.TYPE, (payload, context) -> {
            ServerPlayer serverPlayer = context.player();
            if (!(serverPlayer.level() instanceof ServerLevel level)) {
                return;
            }
            if (!modEnabled || serverPlayer.isSpectator()) {
                return;
            }

            Entity target = level.getEntity(payload.entityId());
            if (target instanceof Mob mob) {
                tryDisarmMob(serverPlayer, level, mob);
            }
        });

        // همگام‌سازی مجدد تنظیمات هنگام ورود به دنیا (در صورت تغییر در منوی My Mod)
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            loadConfig();
            LOOT_LOCK_TICKS.clear();
        });

        // ثبت دستور /disarmmobs برای کنترل در چت و اتصال خودکار به منوی My Mod
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("disarmmobs")
                    .then(Commands.literal("on").executes(ctx -> {
                        modEnabled = true;
                        saveConfig();
                        ctx.getSource().sendSuccess(() -> Component.literal("ماد Disarm Mobs روشن شد (کلید G).")
                                .withStyle(ChatFormatting.GREEN), false);
                        return 1;
                    }))
                    .then(Commands.literal("off").executes(ctx -> {
                        modEnabled = false;
                        saveConfig();
                        ctx.getSource().sendSuccess(() -> Component.literal("ماد Disarm Mobs خاموش شد.")
                                .withStyle(ChatFormatting.RED), false);
                        return 1;
                    }))
                    .then(Commands.literal("chance")
                            .then(Commands.argument("percent", IntegerArgumentType.integer(1, 100))
                                    .executes(ctx -> {
                                        disarmChance = IntegerArgumentType.getInteger(ctx, "percent");
                                        modEnabled = true;
                                        saveConfig();
                                        ctx.getSource().sendSuccess(() -> Component.literal("شانس گرفتن آیتم ماب روی " + disarmChance + "٪ تنظیم شد.")
                                                .withStyle(ChatFormatting.GOLD), false);
                                        return 1;
                                    })))
                    .executes(ctx -> {
                        modEnabled = !modEnabled;
                        saveConfig();
                        ctx.getSource().sendSuccess(() -> Component.literal(
                                        modEnabled ? "ماد Disarm Mobs روشن است (شانس: " + disarmChance + "٪)." : "ماد Disarm Mobs خاموش شد.")
                                .withStyle(modEnabled ? ChatFormatting.GREEN : ChatFormatting.RED), false);
                        return 1;
                    }));
        });

        // بازگرداندن قابلیت برداشتن آیتم ماب‌ها پس از اتمام ۵ ثانیه محافظت
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (LOOT_LOCK_TICKS.isEmpty()) {
                return;
            }
            Iterator<Map.Entry<UUID, Integer>> it = LOOT_LOCK_TICKS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Integer> entry = it.next();
                int remaining = entry.getValue() - 1;
                if (remaining <= 0) {
                    UUID mobId = entry.getKey();
                    for (ServerLevel level : server.getAllLevels()) {
                        Entity entity = level.getEntity(mobId);
                        if (entity instanceof Mob mob) {
                            mob.setCanPickUpLoot(true);
                            break;
                        }
                    }
                    it.remove();
                } else {
                    entry.setValue(remaining);
                }
            }
        });
    }

    /**
     * بررسی ایمنی و برداشتن سلاح یا آیتم از دست ماب در سمت سرور
     */
    private static void tryDisarmMob(ServerPlayer serverPlayer, ServerLevel level, Mob mob) {
        if (!mob.isAlive() || mob.level() != level) {
            return;
        }

        // بررسی فاصله مجاز بازیکن تا ماب
        double maxReach = serverPlayer.entityInteractionRange() + 2.0;
        if (serverPlayer.distanceToSqr(mob) > maxReach * maxReach) {
            return;
        }

        // محافظت از ویلیجرها، تریدرها، Allay و حیوانات اهلی بازیکنان دیگر
        EntityType<?> type = mob.getType();
        if (type == EntityType.VILLAGER || type == EntityType.WANDERING_TRADER || type == EntityType.ALLAY) {
            return;
        }
        if (mob instanceof TamableAnimal tamable && tamable.isTame() && !tamable.isOwnedBy(serverPlayer)) {
            return;
        }

        // بررسی دست اصلی (MAINHAND) و سپس دست دوم (OFFHAND) ماب
        EquipmentSlot targetSlot = null;
        ItemStack heldWeapon = mob.getItemBySlot(EquipmentSlot.MAINHAND);
        if (!heldWeapon.isEmpty()) {
            targetSlot = EquipmentSlot.MAINHAND;
        } else {
            ItemStack offhandItem = mob.getItemBySlot(EquipmentSlot.OFFHAND);
            if (!offhandItem.isEmpty()) {
                heldWeapon = offhandItem;
                targetSlot = EquipmentSlot.OFFHAND;
            }
        }

        if (targetSlot == null || heldWeapon.isEmpty()) {
            serverPlayer.sendSystemMessage(
                    Component.literal("این ماب هیچ سلاح یا آیتمی در دست ندارد!").withStyle(ChatFormatting.GRAY),
                    true
            );
            return;
        }

        // بررسی درصد شانس
        if (disarmChance < 100 && level.getRandom().nextInt(100) >= disarmChance) {
            serverPlayer.swing(InteractionHand.MAIN_HAND, true);
            serverPlayer.sendSystemMessage(
                    Component.literal("✖ تلاش برای گرفتن آیتم ناموفق بود!").withStyle(ChatFormatting.YELLOW),
                    true
            );
            return;
        }

        // کپی کامل آیتم (با حفظ انچنت‌ها، تیر داخل کراسبو و دوام) و خالی کردن دست ماب
        ItemStack takenWeapon = heldWeapon.copy();
        mob.setItemSlot(targetSlot, ItemStack.EMPTY);

        // بازنشانی انیمیشن و هوش مصنوعی ماب (جلوگیری از گیر کردن دست پیلیجر و تغییر روان اسکلتون به حمله نزدیک)
        resetMobWeaponState(mob);

        // انتقال آیتم به دست خالی بازیکن یا اینونتوری
        if (serverPlayer.getMainHandItem().isEmpty()) {
            serverPlayer.setItemInHand(InteractionHand.MAIN_HAND, takenWeapon);
        } else if (!serverPlayer.getInventory().add(takenWeapon)) {
            lockMobLootPickup(mob);
            serverPlayer.drop(takenWeapon, false);
        }

        serverPlayer.swing(InteractionHand.MAIN_HAND, true);
        level.playSound(
                null,
                mob.getX(),
                mob.getY(),
                mob.getZ(),
                SoundEvents.ITEM_PICKUP,
                SoundSource.PLAYERS,
                0.9f,
                1.25f
        );

        serverPlayer.sendSystemMessage(
                Component.literal("✔ ").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                        .append(takenWeapon.getHoverName().copy().withStyle(ChatFormatting.AQUA))
                        .append(Component.literal(" از دست ").withStyle(ChatFormatting.WHITE))
                        .append(mob.getDisplayName().copy().withStyle(ChatFormatting.GOLD))
                        .append(Component.literal(" گرفته شد!").withStyle(ChatFormatting.WHITE)),
                true
        );
    }

    private static void resetMobWeaponState(Mob mob) {
        mob.stopUsingItem();
        if (mob instanceof CrossbowAttackMob crossbowMob) {
            crossbowMob.setChargingCrossbow(false);
        }
    }

    private static void lockMobLootPickup(Mob mob) {
        if (mob.canPickUpLoot()) {
            mob.setCanPickUpLoot(false);
            LOOT_LOCK_TICKS.put(mob.getUUID(), 100);
        }
    }

    private static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                Properties props = new Properties();
                try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
                    props.load(in);
                }
                modEnabled = Boolean.parseBoolean(props.getProperty("enabled", "true"));
                int loadedChance = Integer.parseInt(props.getProperty("chance", "100"));
                disarmChance = Math.max(1, Math.min(100, loadedChance));
            } else {
                saveConfig();
            }
        } catch (Exception ignored) {
        }
    }

    private static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Properties props = new Properties();
            props.setProperty("enabled", Boolean.toString(modEnabled));
            props.setProperty("chance", Integer.toString(disarmChance));
            props.setProperty("chance.label", "شانس خلع‌سلاح");
            props.setProperty("chance.steps", "25,50,75,100");
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "Disarm Mobs Configuration");
            }
        } catch (Exception ignored) {
        }
    }
}