package net.cmdalias;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Proxy alias support: sends the BungeeCord-style plugin message
 * {@code bungeecord:main} with payload {@code Connect} + server name, which
 * Gate/Velocity intercept and turn into a server switch (same as /server).
 */
public final class ProxyConnect {
	public static final String PREFIX = "proxy:";
	private static final Identifier CHANNEL = Identifier.fromNamespaceAndPath("bungeecord", "main");
	private static final Pattern SERVER_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
	private static boolean registered;

	private ProxyConnect() {
	}

	/** Registers the serverbound-to-client payload type. Server side only; the client never needs it. */
	public static void register() {
		if (registered) {
			return;
		}
		registered = true;
		try {
			PayloadTypeRegistry.clientboundPlay().register(Payload.TYPE, Payload.CODEC);
		} catch (Throwable throwable) {
			CmdAliasMod.LOGGER.warn("Could not register the {} payload; proxy aliases may not work", CHANNEL, throwable);
		}
	}

	/** Returns the server name for a {@code proxy:<server>} alias target, or {@code null} if it is not one. */
	public static String proxyServer(String command) {
		if (command == null) {
			return null;
		}
		String normalized = command.trim();
		if (normalized.startsWith("/")) {
			normalized = normalized.substring(1);
		}
		if (!normalized.startsWith(PREFIX)) {
			return null;
		}
		String server = normalized.substring(PREFIX.length()).trim();
		return server.isEmpty() ? null : server;
	}

	public static boolean isValidServerName(String server) {
		return server != null && SERVER_NAME.matcher(server).matches();
	}

	/** Sends the proxy transfer for the player. Returns false if the server name is invalid. */
	public static boolean send(ServerPlayer player, String server) {
		if (!isValidServerName(server)) {
			return false;
		}
		ServerPlayNetworking.send(player, new Payload(encode(server)));
		if (AliasManager.proxyTransferMessage) {
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal("Connecting to " + server + "...")
				.withStyle(net.minecraft.ChatFormatting.YELLOW));
		}
		CmdAliasMod.LOGGER.info("Proxy alias: sent Connect {} for {}", server, player.getGameProfile().name());
		return true;
	}

	/** {@code Connect} + server name, each as Java {@code writeUTF} (2-byte length + modified UTF-8), raw. */
	public static byte[] encode(String server) {
		try {
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			DataOutputStream out = new DataOutputStream(bytes);
			out.writeUTF("Connect");
			out.writeUTF(server);
			out.flush();
			return bytes.toByteArray();
		} catch (IOException exception) {
			throw new IllegalStateException("Failed to encode proxy Connect payload", exception);
		}
	}

	public record Payload(byte[] data) implements CustomPacketPayload {
		public static final Type<Payload> TYPE = new Type<>(CHANNEL);
		public static final StreamCodec<RegistryFriendlyByteBuf, Payload> CODEC = StreamCodec.of(
			(buffer, payload) -> buffer.writeBytes(payload.data),
			buffer -> {
				byte[] data = new byte[buffer.readableBytes()];
				buffer.readBytes(data);
				return new Payload(data);
			}
		);

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return TYPE;
		}
	}
}
