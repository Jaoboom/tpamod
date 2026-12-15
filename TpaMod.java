package th.tpa;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * /tpa <player>  -> target gets [Accept] / [Deny] buttons in chat.
 * Runs on the (integrated or dedicated) server; clients do not need the mod
 * unless they are the one hosting/LAN.
 */
public class TpaMod implements ModInitializer {

    private static final long TIMEOUT_MS = 60_000L;
    private static final long COOLDOWN_MS = 10_000L;

    private record Request(UUID from, long expiresAt) {}

    // key = target player's UUID (newest request wins)
    private final Map<UUID, Request> requests = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private int tickCounter = 0;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("tpa")
                    .then(Commands.argument("player", EntityArgument.player())
                            .executes(this::sendRequest)));
            dispatcher.register(Commands.literal("tpaccept")
                    .executes(ctx -> accept(ctx)));
            dispatcher.register(Commands.literal("tpdeny")
                    .executes(ctx -> deny(ctx)));
        });

        // Notify senders when their request expires (checked once per second)
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++tickCounter < 20) return;
            tickCounter = 0;
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<UUID, Request>> it = requests.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Request> e = it.next();
                if (e.getValue().expiresAt() <= now) {
                    it.remove();
                    ServerPlayer sender = server.getPlayerList().getPlayer(e.getValue().from());
                    ServerPlayer target = server.getPlayerList().getPlayer(e.getKey());
                    if (sender != null) {
                        Component who = target != null ? target.getName() : Component.literal("?");
                        sender.sendSystemMessage(prefix()
                                .append(Component.literal("คำขอวาร์ปไปหา ").withStyle(ChatFormatting.GRAY))
                                .append(who.copy().withStyle(ChatFormatting.WHITE))
                                .append(Component.literal(" หมดอายุแล้ว").withStyle(ChatFormatting.GRAY)));
                    }
                }
            }
        });
    }

    // ---------- commands ----------

    private int sendRequest(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer from = ctx.getSource().getPlayerOrException();
        ServerPlayer to = EntityArgument.getPlayer(ctx, "player");

        if (from.getUUID().equals(to.getUUID())) {
            from.sendSystemMessage(prefix().append(
                    Component.literal("ไม่สามารถส่งคำขอหาตัวเองได้").withStyle(ChatFormatting.RED)));
            return 0;
        }

        long now = System.currentTimeMillis();
        long last = cooldowns.getOrDefault(from.getUUID(), 0L);
        long remain = (last + COOLDOWN_MS - now + 999) / 1000;
        if (remain > 0) {
            from.sendSystemMessage(prefix().append(
                    Component.literal("กรุณารออีก " + remain + " วินาที").withStyle(ChatFormatting.RED)));
            return 0;
        }
        cooldowns.put(from.getUUID(), now);
        requests.put(to.getUUID(), new Request(from.getUUID(), now + TIMEOUT_MS));

        from.sendSystemMessage(prefix()
                .append(Component.literal("ส่งคำขอวาร์ปไปหา ").withStyle(ChatFormatting.GRAY))
                .append(to.getName().copy().withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" แล้ว").withStyle(ChatFormatting.GRAY)));

        to.sendSystemMessage(prefix()
                .append(from.getName().copy().withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" ต้องการวาร์ปมาหาคุณ").withStyle(ChatFormatting.GRAY)));
        to.sendSystemMessage(button("[ รับ ]", ChatFormatting.GREEN, "/tpaccept")
                .append(Component.literal("   "))
                .append(button("[ ยกเลิก ]", ChatFormatting.RED, "/tpdeny")));
        return 1;
    }

    private int accept(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer target = ctx.getSource().getPlayerOrException();
        MinecraftServer server = ctx.getSource().getServer();
        Request req = requests.remove(target.getUUID());
        if (req == null || req.expiresAt() <= System.currentTimeMillis()) {
            target.sendSystemMessage(prefix().append(
                    Component.literal("ไม่มีคำขอวาร์ปที่รออยู่").withStyle(ChatFormatting.RED)));
            return 0;
        }
        ServerPlayer sender = server.getPlayerList().getPlayer(req.from());
        if (sender == null) {
            target.sendSystemMessage(prefix().append(
                    Component.literal("ผู้ส่งคำขอออฟไลน์แล้ว").withStyle(ChatFormatting.RED)));
            return 0;
        }
        target.sendSystemMessage(prefix()
                .append(Component.literal("คุณรับคำขอของ ").withStyle(ChatFormatting.GREEN))
                .append(sender.getName().copy().withStyle(ChatFormatting.WHITE)));
        sender.sendSystemMessage(prefix()
                .append(target.getName().copy().withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" รับคำขอของคุณ กำลังวาร์ป...").withStyle(ChatFormatting.GREEN)));

        // Use the vanilla /tp so dimension changes etc. are handled by the game itself
        server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack(),
                "tp " + sender.getUUID() + " " + target.getUUID());
        return 1;
    }

    private int deny(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer target = ctx.getSource().getPlayerOrException();
        MinecraftServer server = ctx.getSource().getServer();
        Request req = requests.remove(target.getUUID());
        if (req == null) {
            target.sendSystemMessage(prefix().append(
                    Component.literal("ไม่มีคำขอวาร์ปที่รออยู่").withStyle(ChatFormatting.RED)));
            return 0;
        }
        ServerPlayer sender = server.getPlayerList().getPlayer(req.from());
        target.sendSystemMessage(prefix().append(
                Component.literal("คุณปฏิเสธคำขอวาร์ปแล้ว").withStyle(ChatFormatting.GRAY)));
        if (sender != null) {
            sender.sendSystemMessage(prefix()
                    .append(target.getName().copy().withStyle(ChatFormatting.WHITE))
                    .append(Component.literal(" ปฏิเสธคำขอของคุณ").withStyle(ChatFormatting.RED)));
        }
        return 1;
    }

    // ---------- helpers ----------

    private static MutableComponent prefix() {
        return Component.literal("TPA").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD)
                .append(Component.literal(" » ").withStyle(ChatFormatting.DARK_GRAY));
    }

    private static MutableComponent button(String label, ChatFormatting color, String command) {
        return Component.literal(label).withStyle(Style.EMPTY
                .withColor(color)
                .withBold(true)
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
    }
}
