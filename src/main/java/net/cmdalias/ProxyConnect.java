package net.cmdalias;

import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

public final class ProxyConnect {
	private static final Map<ServerPlayer, Long> LAST_REQUEST = new WeakHashMap<>();
	private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(2);

	private ProxyConnect() {
	}

	static boolean acquire(ServerPlayer player, long now) {
		Long last = LAST_REQUEST.get(player);
		if (last != null && now - last < COOLDOWN) return false;
		LAST_REQUEST.put(player, now);
		return true;
	}

	static boolean request(ServerPlayer player, String server) {
		if (!acquire(player, System.nanoTime())) {
			player.sendSystemMessage(Component.literal("Please wait before using another proxy alias."));
			return false;
		}
		player.connection.send(new ClientboundCustomPayloadPacket(new Connect(server)));
		player.sendSystemMessage(Component.literal("Requested transfer to " + server + "."));
		return true;
	}

	static void disconnect(ServerPlayer player) {
		LAST_REQUEST.remove(player);
	}

	public record Connect(String server) implements CustomPacketPayload {
		private static final Type<Connect> TYPE = new Type<>(Identifier.fromNamespaceAndPath("bungeecord", "main"));

		public Connect {
			if (!ProxyTarget.isValid("@proxy:" + server) || server == null) {
				throw new IllegalArgumentException("Invalid proxy destination");
			}
		}

		@Override
		public Type<Connect> type() {
			return TYPE;
		}
	}
}
