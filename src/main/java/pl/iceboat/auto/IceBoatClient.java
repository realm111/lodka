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

    private static final double MIN_LOOKAHEAD = 24.0;
    private static final double MAX_LOOKAHEAD = 64.0;
    private static final double SIDE = 0.8;
    private static final double PLAYER_RADIUS = 3.5;
    private static final int MAX_ANGLE = 90;
    private static final int ANGLE_STEP = 5;
    private static final double KEEP_DIRECTION = 0.15; // im wieksze, tym mocniej trzyma kierunek
    private static final double DIRECTION_FOLLOW = 0.15; // jak szybko kierunek dopasowuje sie do zakretu

    private static boolean enabled = false;
    private static boolean holding = false;
    private static boolean hasTravelYaw = false;
    private static double travelYaw = 0;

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
        hasTravelYaw = false; // przy kazdym wlaczeniu zapamietuje kierunek od nowa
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
            return;
        }

        List<Player> others = new ArrayList<>();
        for (Player o : level.players()) {
            if (o == p || o.isSpectator()) continue;
            if (o.getVehicle() == boat) continue;
            others.add(o);
        }

        double yaw = boat.getYRot();
        if (!hasTravelYaw) {
            travelYaw = yaw;
            hasTravelYaw = true;
        }

        double bx = boat.getX();
        double bz = boat.getZ();
        double by = boat.getY();
        int under = Mth.floor(by - 0.5);
        double speed = boat.getDeltaMovement().horizontalDistance(); // bloki na tick
        double lookahead = Mth.clamp(speed * 20.0, MIN_LOOKAHEAD, MAX_LOOKAHEAD);

        double bestAbs = yaw;
        double bestScore = -1e9;
        double bestLen = 0;

        for (int off = -MAX_ANGLE; off <= MAX_ANGLE; off += ANGLE_STEP) {
            double abs = yaw + off;
            double len = rayLength(level, others, bx, bz, by, under, abs, lookahead);
            double away = Math.abs(Mth.wrapDegrees(abs - travelYaw));
            double score = len - away * KEEP_DIRECTION * (lookahead / 24.0);
            if (score > bestScore) {
                bestScore = score;
                bestAbs = abs;
                bestLen = len;
            }
        }

        // kierunek podrozy powoli dopasowuje sie do drogi (tak "uczy sie" zakretow)
        if (bestLen >= 8.0) {
            travelYaw += Mth.wrapDegrees(bestAbs - travelYaw) * DIRECTION_FOLLOW;
        }

        double diff = Mth.wrapDegrees(bestAbs - yaw); // dodatni => skret w prawo

        boolean forward = true;
        boolean back = false;
        boolean left = false;
        boolean right = false;

        double brakeDist = Math.max(3.0, speed * 6.0);
        if (bestLen < brakeDist) {
            forward = false;
            back = true;
        } else {
            if (diff > 3) right = true;
            else if (diff < -3) left = true;
            if (Math.abs(diff) > 50) forward = false;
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
