package com.example;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;

/**
 * بخش کلاینت ماد Disarm Mobs - ثبت کلید قابل تغییر در تنظیمات Controls بازی (پیش‌فرض: G)
 */
@Environment(EnvType.CLIENT)
public class DisarmMobsClient implements ClientModInitializer {

    private static KeyMapping disarmKey;

    @Override
    public void onInitializeClient() {
        // ثبت دسته‌بندی و کلید میانبر در منوی Options -> Controls -> Key Binds
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(DisarmMobsMod.MOD_ID, "main")
        );

        disarmKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.disarmmobs.disarm",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_G,
                category
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) {
                return;
            }

            while (disarmKey.consumeClick()) {
                if (client.player.isSpectator()) {
                    continue;
                }

                Mob targetMob = findLookedAtMob(client);
                if (targetMob == null) {
                    client.player.sendSystemMessage(
                            Component.literal("به یک ماب نزدیک نگاه کنید و کلید خلع‌سلاح را بزنید.").withStyle(ChatFormatting.GRAY),
                            true
                    );
                    continue;
                }

                // ارسال درخواست به سرور برای برداشتن سلاح ماب هدف
                ClientPlayNetworking.send(new DisarmMobsMod.DisarmMobPayload(targetMob.getId()));
            }
        });
    }

    /**
     * پیدا کردن دقیق مابی که بازیکن در محدوده دید و دسترس به آن نگاه می‌کند (بدون عبور از دیوار)
     */
    private static Mob findLookedAtMob(Minecraft client) {
        if (client.player == null || client.level == null) {
            return null;
        }

        // اولویت اول: مابی که مستقیم زیر نشانه وسط صفحه (Crosshair) است
        if (client.crosshairPickEntity instanceof Mob directMob && directMob.isAlive()) {
            return directMob;
        }

        // اولویت دوم: بررسی خط دید بازیکن تا برد ۴.۵ بلاک (با در نظر گرفتن دیوارها)
        double maxDistance = Math.max(4.5, client.player.entityInteractionRange() + 1.0);
        Vec3 eyePos = client.player.getEyePosition(1.0f);
        Vec3 lookVec = client.player.getViewVector(1.0f);
        Vec3 endPos = eyePos.add(lookVec.scale(maxDistance));

        // محدود کردن فاصله به اولین بلاک جامد (دیوار)
        HitResult blockHit = client.player.pick(maxDistance, 0.0f, false);
        double effectiveMaxSq = maxDistance * maxDistance;
        if (blockHit.getType() != HitResult.Type.MISS) {
            effectiveMaxSq = blockHit.getLocation().distanceToSqr(eyePos);
            endPos = blockHit.getLocation();
        }

        AABB searchBox = client.player.getBoundingBox().expandTowards(lookVec.scale(maxDistance)).inflate(0.75);
        List<Entity> candidates = client.level.getEntities(
                client.player,
                searchBox,
                entity -> entity instanceof Mob mob && mob.isAlive() && !entity.isSpectator()
        );

        Mob closestMob = null;
        double closestDistSq = effectiveMaxSq;

        for (Entity entity : candidates) {
            AABB box = entity.getBoundingBox().inflate(entity.getPickRadius() + 0.15);
            Optional<Vec3> hitPoint = box.clip(eyePos, endPos);
            if (hitPoint.isPresent()) {
                double distSq = eyePos.distanceToSqr(hitPoint.get());
                if (distSq < closestDistSq) {
                    closestDistSq = distSq;
                    closestMob = (Mob) entity;
                }
            }
        }

        return closestMob;
    }
}