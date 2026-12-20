package pl.iceboat.auto;

import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

public class IceBoatClient implements ClientModInitializer {

    // ---------- USTAWIENIA (do dostrajania) ----------
    private static final double MIN_LOOKAHEAD = 24.0;
    private static final double MAX_LOOKAHEAD = 64.0;
    private static final double LEG2_MAX = 30.0;      // jak daleko patrzy za zakret
    private static final double SIDE = 0.8;
    private static final double PLAYER_RADIUS = 3.5;
    private static final double KEEP_DIRECTION = 0.10; // trzymanie kierunku poczatkowego
    private static final double DAMPING = 7.0;         // tlumienie bujania (wieksze = mniej bujania)
    private static final double DEADBAND = 2.5;        // martwa strefa skretu (stopnie)
    private static final double DIRECTION_FOLLOW = 0.15;

    private static boolean enabled = false;
    private static boolean holding = false;
    private static boolean hasTravelYaw = false;
    private static boolean hasLastYaw = false;
    private static double travelYaw = 0;
    private static double lastYaw = 0;

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> register(dispatcher));
        ClientTickEvents.START_CLIENT_TICK.register(IceBoatClient::tick);
    }

    private static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommandManager.literal("iceboat")
                .executes(c -> {
                    set(!enabled, c.getSource());
                    return 1;
                })
                .then(ClientCommandManager.literal("on").executes(c -> {
                    set(true, c.getSource());
                    return 1;
                }))
                .then(ClientCommandManager.literal("off").executes(c -> {
                    set(false, c.getSource());
                    return 1;
                })));
    }

    private static void set(boolean value, FabricClientCommandSource src) {
        enabled = value;
        hasTravelYaw = false;
        hasLastYaw = false;
        if (!enabled) releaseKeys(Minecraft.getInstance());
        src.sendFeedback(Component.literal("IceBoat Auto: " + (enabled ? "WLACZONY" : "WYLACZONY")));
    }

    private static void releaseKeys(Minecraft mc) {
        if (mc.options == null) return;
        mc.options.keyUp.setDown(false);
        mc.options.keyDown.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
        holding = false;
    }

    private static boolean isBoat(Entity e) {
        var key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        String path = key.getPath();
        return path.contains("boat") || path.contains("raft");
    }

    private static void tick(Minecraft mc) {
        LocalPlayer p = mc.player;
        ClientLevel level = mc.level;
        if (!enabled || p == null || level == null) {
            if (holding) releaseKeys(mc);
            return;
        }
        Entity boat = p.getVehicle();
        if (boat == null || !isBoat(boat) || boat.getControllingPassenger() != p) {
            if (holding) releaseKeys(mc);
            hasTravelYaw = false;
            hasLastYaw = false;
            return;
        }

        List<Player> others = new ArrayList<>();
        for (Player o : level.players()) {
            if (o == p || o.isSpectator()) continue;
            if (o.getVehicle() == boat) continue;
            others.add(o);
        }

        double yaw = boat.getYRot();
        double yawRate = hasLastYaw ? Mth.wrapDegrees(yaw - lastYaw) : 0.0;
        lastYaw = yaw;
        hasLastYaw = true;
        if (!hasTravelYaw) {
            travelYaw = yaw;
            hasTravelYaw = true;
        }

        var vel = boat.getDeltaMovement();
        double speed = vel.horizontalDistance();
        // kierunek ruchu (lodz na lodzie slizga sie bokiem), a gdy stoi - kierunek dziobu
        double ref = speed > 0.2 ? Math.toDegrees(Math.atan2(-vel.x, vel.z)) : yaw;

        double bx = boat.getX();
        double bz = boat.getZ();
        double by = boat.getY();
        int under = Mth.floor(by - 0.5);
        double lookahead = Mth.clamp(speed * 20.0, MIN_LOOKAHEAD, MAX_LOOKAHEAD);

        // ---------- planowanie 2 odcinkow: prosto, a potem za zakret ----------
        double bestTotal = -1e9;
        double bestA1 = ref, bestL1 = 0, bestA2 = ref, bestL2 = 0;

        for (int off1 = -90; off1 <= 90; off1 += 10) {
            double a1 = ref + off1;
            double l1 = rayLength(level, others, bx, bz, by, under, a1, lookahead);
            double score = l1 - Math.abs(Mth.wrapDegrees(a1 - travelYaw)) * KEEP_DIRECTION;

            double a2 = a1;
            double l2 = 0;
            if (l1 > 2.0 && l1 < lookahead - 0.5) {
                // lod sie konczy -> sprawdz dokad prowadzi dalej (zakret)
                double rad = Math.toRadians(a1);
                double px = bx + (-Math.sin(rad)) * (l1 - 0.5);
                double pz = bz + Math.cos(rad) * (l1 - 0.5);
                for (int off2 = -90; off2 <= 90; off2 += 20) {
                    if (off2 == 0) continue;
                    double aa = a1 + off2;
                    double ll = rayLength(level, others, px, pz, by, under, aa, LEG2_MAX);
                    if (ll > l2) {
                        l2 = ll;
                        a2 = aa;
                    }
                }
            }
            double total = score + 0.7 * l2;
            if (total > bestTotal) {
                bestTotal = total;
                bestA1 = a1;
                bestL1 = l1;
                bestA2 = a2;
                bestL2 = l2;
            }
        }

        // ---------- punkt celu na trasie (zaczyna skret przed zakretem) ----------
        double aimDist = Mth.clamp(speed * 5.0 + 4.0, 6.0, 24.0);
        double targetYaw = bestA1;
        if (bestL2 > 0 && aimDist > bestL1) {
            double rad1 = Math.toRadians(bestA1);
            double px = bx + (-Math.sin(rad1)) * (bestL1 - 0.5);
            double pz = bz + Math.cos(rad1) * (bestL1 - 0.5);
            double rad2 = Math.toRadians(bestA2);
            double extra = Math.min(aimDist - bestL1, bestL2);
            double qx = px + (-Math.sin(rad2)) * extra;
            double qz = pz + Math.cos(rad2) * extra;
            targetYaw = Math.toDegrees(Math.atan2(-(qx - bx), qz - bz));
        }

        double pathLen = bestL1 + bestL2;
        if (pathLen >= 8.0) {
            travelYaw += Mth.wrapDegrees(targetYaw - travelYaw) * DIRECTION_FOLLOW;
        }

        // ---------- sterowanie z tlumieniem ----------
        double error = Mth.wrapDegrees(targetYaw - yaw); // dodatni => w prawo
        double predicted = error - yawRate * DAMPING;

        boolean forward = true;
        boolean back = false;
        boolean left = false;
        boolean right = false;

        double brakeDist = Math.max(3.0, speed * 6.0);
        if (pathLen < brakeDist) {
            forward = false;
            back = true;
        } else {
            if (predicted > DEADBAND) right = true;
            else if (predicted < -DEADBAND) left = true;
            if (Math.abs(error) > 45) forward = false;
        }

        mc.options.keyUp.setDown(forward);
        mc.options.keyDown.setDown(back);
        mc.options.keyLeft.setDown(left);
        mc.options.keyRight.setDown(right);
        holding = true;
    }

    private static double rayLength(ClientLevel level, List<Player> others,
                                    double bx, double bz, double by, int under,
                                    double yawDeg, double maxDist) {
        double rad = Math.toRadians(yawDeg);
        double dx = -Math.sin(rad);
        double dz = Math.cos(rad);
        double px = -dz;
        double pz = dx;

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        double d = 1.0;
        double last = 0;
        while (d <= maxDist) {
            double cx = bx + dx * d;
            double cz = bz + dz * d;

            for (Player o : others) {
                double ox = o.getX() - cx;
                double oz = o.getZ() - cz;
                if (ox * ox + oz * oz < PLAYER_RADIUS * PLAYER_RADIUS && Math.abs(o.getY() - by) < 3.0) {
                    return last;
                }
            }

            for (int i = -1; i <= 1; i++) {
                double sx = cx + px * SIDE * i;
                double sz = cz + pz * SIDE * i;
                pos.set(Mth.floor(sx), under, Mth.floor(sz));
                BlockState floor = level.getBlockState(pos);
                if (!floor.is(BlockTags.ICE)) return last;
                pos.set(Mth.floor(sx), under + 1, Mth.floor(sz));
                BlockState above = level.getBlockState(pos);
                if (!above.getCollisionShape(level, pos).isEmpty()) return last;
            }
            last = d;
            d += (d < 8.0) ? 0.5 : 1.0;
        }
        return last;
    }
}
