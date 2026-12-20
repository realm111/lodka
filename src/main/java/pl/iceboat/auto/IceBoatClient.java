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

    // --- ustawienia ---
    private static final double MAX_LOOKAHEAD = 20.0;  // jak daleko patrzy w przod (bloki)
    private static final double STEP = 0.5;            // krok skanowania
    private static final double SIDE = 0.8;            // szerokosc lodzi (po bokach od srodka)
    private static final double PLAYER_RADIUS = 3.5;   // minimalny odstep od innych graczy
    private static final int MAX_ANGLE = 80;           // maks. skret skanowany w lewo/prawo
    private static final int ANGLE_STEP = 5;
    private static final double BRAKE_BELOW = 3.0;     // jak droga < tyle => hamuj

    private static boolean enabled = false;
    private static boolean holding = false;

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
            return;
        }

        // inni gracze (bez nas, bez pasazerow naszej lodzi, bez spectatorow)
        List<Player> others = new ArrayList<>();
        for (Player o : level.players()) {
            if (o == p || o.isSpectator()) continue;
            if (o.getVehicle() == boat) continue;
            others.add(o);
        }

        double yaw = boat.getYRot();
        double bx = boat.getX();
        double bz = boat.getZ();
        double by = boat.getY();
        int under = Mth.floor(by - 0.5);

        int bestOff = 0;
        double bestScore = -1e9;
        double bestLen = 0;

        for (int off = -MAX_ANGLE; off <= MAX_ANGLE; off += ANGLE_STEP) {
            double len = rayLength(level, others, bx, bz, by, under, yaw + off);
            double score = len - Math.abs(off) * 0.06;
            if (score > bestScore) {
                bestScore = score;
                bestOff = off;
                bestLen = len;
            }
        }

        boolean forward = true;
        boolean back = false;
        boolean left = false;
        boolean right = false;

        if (bestLen < BRAKE_BELOW) {
            // nic przed nami (sciana / brak lodu / gracz) -> hamuj
            forward = false;
            back = true;
        } else {
            // dodatni offset => yaw rosnie => skret w prawo
            if (bestOff > 3) right = true;
            else if (bestOff < -3) left = true;
            if (Math.abs(bestOff) > 50) forward = false; // ostry zakret - nie dodawaj gazu
        }

        mc.options.keyUp.setDown(forward);
        mc.options.keyDown.setDown(back);
        mc.options.keyLeft.setDown(left);
        mc.options.keyRight.setDown(right);
        holding = true;
    }

    /** Zwraca dlugosc (w blokach) bezpiecznej trasy po lodzie w danym kierunku. */
    private static double rayLength(ClientLevel level, List<Player> others,
                                    double bx, double bz, double by, int under, double yawDeg) {
        double rad = Math.toRadians(yawDeg);
        double dx = -Math.sin(rad);
        double dz = Math.cos(rad);
        double px = -dz; // wektor prostopadly
        double pz = dx;

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        double d = STEP * 2; // zaczynamy troche przed lodzia
        double last = 0;
        for (; d <= MAX_LOOKAHEAD; d += STEP) {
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
        }
        return last;
    }
}
