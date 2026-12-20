package me.example.tpacombat;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.minecraft.world.entity.Relative;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class TpaCombat implements ModInitializer {

    private static final int COMBAT_TICKS = 10 * 20;      // 컴뱃 10초
    private static final int TPA_EXPIRE_TICKS = 60 * 20;  // TPA 요청 60초 후 만료

    // 컴뱃: 플레이어 -> 종료 tick
    private static final Map<UUID, Integer> COMBAT_END = new HashMap<>();
    private static final Map<UUID, ServerBossEvent> BARS = new HashMap<>();

    // TPA: 받는 사람 -> 요청
    private record Request(UUID from, int expireTick) {}
    private static final Map<UUID, Request> REQUESTS = new HashMap<>();

    private static boolean stopping = false;

    @Override
    public void onInitialize() {

        // ── 서버 시작/종료 처리 (종료할 때 전원 사망 방지) ──
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            stopping = false;
            COMBAT_END.clear();
            BARS.clear();
            REQUESTS.clear();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stopping = true);

        // ── 컴뱃: 플레이어가 플레이어를 때렸을 때 ──
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damage, blocked) -> {
            if (!(entity instanceof ServerPlayer victim)) return;
            // 화살 등 투사체는 getEntity()가 쏜 사람을 돌려줍니다
            if (!(source.getEntity() instanceof ServerPlayer attacker)) return;
            if (attacker == victim) return;

            MinecraftServer server = victim.level().getServer();
            int now = server.getTickCount();
            tag(attacker, now);
            tag(victim, now);
        });

        // ── 죽으면 컴뱃 해제 ──
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer p) clearCombat(p.getUUID());
        });

        // ── 컴뱃 중 접속 종료 -> 사망 ──
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer p = handler.getPlayer();
            UUID id = p.getUUID();
            Integer end = COMBAT_END.get(id);

            if (!stopping && end != null && end > server.getTickCount()) {
                p.kill((ServerLevel) p.level());
                server.getPlayerList().broadcastSystemMessage(
                        Component.literal("§c[컴뱃] §f" + p.getName().getString()
                                + "님이 전투 중 도망쳐서 사망했습니다."), false);
            }
            clearCombat(id);
            REQUESTS.remove(id);
        });

        // ── 보스바 갱신 (0.1초마다) ──
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            int now = server.getTickCount();
            if (now % 2 != 0) return;

            Iterator<Map.Entry<UUID, Integer>> it = COMBAT_END.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Integer> en = it.next();
                UUID id = en.getKey();
                int left = en.getValue() - now;
                ServerBossEvent bar = BARS.get(id);

                if (left <= 0) {
                    it.remove();
                    removeBar(id);
                    ServerPlayer p = server.getPlayerList().getPlayer(id);
                    if (p != null) p.sendSystemMessage(Component.literal("§a[컴뱃] §f전투가 종료되었습니다."));
                    continue;
                }
                if (bar != null) {
                    bar.setProgress(Math.max(0f, Math.min(1f, left / (float) COMBAT_TICKS)));
                    bar.setName(Component.literal("§c컴뱃 §f" + String.format("%.1f", left / 20.0) + "초"));
                }
            }
        });

        // ── 명령어 ──
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("tpa")
                    .then(Commands.argument("target", EntityArgument.player())
                            .executes(ctx -> {
                                CommandSourceStack src = ctx.getSource();
                                ServerPlayer from = src.getPlayerOrException();
                                ServerPlayer to = EntityArgument.getPlayer(ctx, "target");

                                if (from == to) {
                                    from.sendSystemMessage(Component.literal("§c자기 자신에게는 보낼 수 없습니다."));
                                    return 0;
                                }
                                int now = src.getServer().getTickCount();
                                REQUESTS.put(to.getUUID(), new Request(from.getUUID(), now + TPA_EXPIRE_TICKS));
                                from.sendSystemMessage(Component.literal("§a" + to.getName().getString()
                                        + "님에게 텔레포트 요청을 보냈습니다. (60초 후 만료)"));
                                to.sendSystemMessage(Component.literal("§e" + from.getName().getString()
                                        + "님이 텔레포트를 요청했습니다."));
                                to.sendSystemMessage(Component.literal("§a/tpaccept §f수락   §c/tpdeny §f거절"));
                                return 1;
                            })));

            dispatcher.register(Commands.literal("tpaccept").executes(ctx -> {
                CommandSourceStack src = ctx.getSource();
                ServerPlayer to = src.getPlayerOrException();
                MinecraftServer server = src.getServer();

                Request req = validRequest(to, server);
                if (req == null) return 0;
                REQUESTS.remove(to.getUUID());

                ServerPlayer from = server.getPlayerList().getPlayer(req.from());
                if (from == null) {
                    to.sendSystemMessage(Component.literal("§c요청한 플레이어가 접속 중이 아닙니다."));
                    return 0;
                }
                if (inCombat(from, server)) {
                    from.sendSystemMessage(Component.literal("§c전투 중에는 텔레포트할 수 없습니다."));
                    to.sendSystemMessage(Component.literal("§c" + from.getName().getString()
                            + "님이 전투 중이라 텔레포트할 수 없습니다."));
                    return 0;
                }

                from.teleportTo((ServerLevel) to.level(), to.getX(), to.getY(), to.getZ(),
                        Set.<Relative>of(), to.getYRot(), to.getXRot(), true);
                from.sendSystemMessage(Component.literal("§a텔레포트 요청이 수락되었습니다."));
                to.sendSystemMessage(Component.literal("§a요청을 수락했습니다."));
                return 1;
            }));

            dispatcher.register(Commands.literal("tpdeny").executes(ctx -> {
                CommandSourceStack src = ctx.getSource();
                ServerPlayer to = src.getPlayerOrException();
                MinecraftServer server = src.getServer();

                Request req = validRequest(to, server);
                if (req == null) return 0;
                REQUESTS.remove(to.getUUID());

                ServerPlayer from = server.getPlayerList().getPlayer(req.from());
                if (from != null) {
                    from.sendSystemMessage(Component.literal("§c" + to.getName().getString()
                            + "님이 텔레포트 요청을 거절했습니다."));
                }
                to.sendSystemMessage(Component.literal("§c요청을 거절했습니다."));
                return 1;
            }));
        });
    }

    // ───────── 컴뱃 도우미 ─────────

    private static void tag(ServerPlayer p, int now) {
        UUID id = p.getUUID();
        boolean already = COMBAT_END.containsKey(id);
        COMBAT_END.put(id, now + COMBAT_TICKS); // 이미 걸려 있으면 10초로 리셋

        if (!already) {
            p.sendSystemMessage(Component.literal("§c[컴뱃] §f전투 중입니다! 지금 나가면 사망 처리됩니다."));
            ServerBossEvent bar = new ServerBossEvent(
                UUID.randomUUID(),
                    Component.literal("§c컴뱃"),
                    BossEvent.BossBarColor.RED,
                    BossEvent.BossBarOverlay.PROGRESS);
            bar.addPlayer(p);
            BARS.put(id, bar);
        }
    }

    private static boolean inCombat(ServerPlayer p, MinecraftServer server) {
        Integer end = COMBAT_END.get(p.getUUID());
        return end != null && end > server.getTickCount();
    }

    private static void clearCombat(UUID id) {
        COMBAT_END.remove(id);
        removeBar(id);
    }

    private static void removeBar(UUID id) {
        ServerBossEvent bar = BARS.remove(id);
        if (bar != null) bar.removeAllPlayers();
    }

    // ───────── TPA 도우미 ─────────

    private static Request validRequest(ServerPlayer to, MinecraftServer server) {
        Request req = REQUESTS.get(to.getUUID());
        if (req == null || req.expireTick() < server.getTickCount()) {
            REQUESTS.remove(to.getUUID());
            to.sendSystemMessage(Component.literal("§c받은 텔레포트 요청이 없습니다."));
            return null;
        }
        return req;
    }
}
