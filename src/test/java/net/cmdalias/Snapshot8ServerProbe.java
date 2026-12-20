package net.cmdalias;

import com.mojang.authlib.GameProfile;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionNode;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ServerPlayerSuggestionContext;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.arguments.GameModeArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class Snapshot8ServerProbe implements ModInitializer {
	private static final PermissionNode<Boolean> PROBE_PERMISSION = PermissionNode.of("cmdalias_probe", "custom");
	private final List<String> executions = new ArrayList<>();
	private final RecordingSource output = new RecordingSource();
	private int assertions;
	private final AtomicBoolean failNextReload = new AtomicBoolean();

	@Override
	public void onInitialize() {
		PermissionEvents.ON_REQUEST.register(new PermissionEvents.OnRequest() {
			@Override
			public <T> T handlePermissionRequest(PermissionContext context, PermissionNode<T> node) {
				return PROBE_PERMISSION.key().equals(node.key()) ? node.cast(context.permissionLevel() == PermissionLevel.GAMEMASTERS) : null;
			}
		});
		var latePhase = Identifier.fromNamespaceAndPath("cmdalias_probe", "late_commands");
		CommandRegistrationCallback.EVENT.addPhaseOrdering(Event.DEFAULT_PHASE, latePhase);
		CommandRegistrationCallback.EVENT.register(latePhase, (dispatcher, context, environment) -> {
			if (dispatcher.getRoot().getChild("savedmode") == null) {
				throw new IllegalStateException("Expected savedmode to be registered before its target");
			}
			if (failNextReload.getAndSet(false)) {
				throw new IllegalStateException("Intentional regression probe reload failure");
			}
			dispatcher.register(Commands.literal("probe_late_mode")
				.then(Commands.argument("mode", GameModeArgument.gameMode())
					.executes(command -> record(GameModeArgument.getGameMode(command, "mode").getName()))));
		});
		CommandRegistrationCallback.EVENT.register((dispatcher, context, environment) -> {
			dispatcher.register(Commands.literal("probe_public").executes(command -> record("public")));
			dispatcher.register(Commands.literal("proxy:status").executes(command -> record("native proxy command")));
			dispatcher.register(Commands.literal("probe_custom").requires(PermissionPredicates.require(PROBE_PERMISSION))
				.executes(command -> record("custom")));
			dispatcher.register(Commands.literal("probe_private")
				.requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_ADMIN)))
				.then(Commands.argument("value", StringArgument.greedyString())
					.executes(command -> record(StringArgument.getString(command, "value")))));
		});
		var verificationPhase = Identifier.fromNamespaceAndPath("cmdalias_probe", "verify_startup");
		ServerLifecycleEvents.SERVER_STARTED.addPhaseOrdering(Event.DEFAULT_PHASE, verificationPhase);
		var reload = new CompletableFuture<Boolean>();
		var expectSuccessfulReload = new AtomicBoolean();
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.addPhaseOrdering(Event.DEFAULT_PHASE, verificationPhase);
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.register(verificationPhase, (server, resources, success) -> {
			if (expectSuccessfulReload.get()) {
				reload.complete(success);
			}
		});
		ServerLifecycleEvents.SERVER_STARTED.register(verificationPhase, server -> {
			try {
				verify(server);
				var previousCommands = server.getCommands();
				reload.orTimeout(45, TimeUnit.SECONDS).whenComplete((success, failure) -> server.execute(() -> {
					try {
						require(failure == null && Boolean.TRUE.equals(success), "/reload did not succeed: " + failure);
						require(server.getCommands() != previousCommands, "/reload did not replace the command trees");
						checkArgumentSuggestions(server, "after /reload");
						execute(server, server.createCommandSourceStack(), "savedmode creative", "creative");
						String result = "PASS: " + assertions + " dedicated server assertions";
						Files.writeString(Path.of("probe-result.txt"), result);
						System.out.println(result);
					} catch (Exception | AssertionError error) {
						error.printStackTrace();
					} finally {
						server.halt(false);
					}
				}));
				failNextReload.set(true);
				server.reloadResources(server.getPackRepository().getSelectedIds()).orTimeout(30, TimeUnit.SECONDS)
					.whenComplete((ignored, failure) -> server.execute(() -> {
						try {
							require(failure != null && failure.toString().contains("Intentional regression probe reload failure"),
								"expected the injected reload failure, got " + failure);
							require(server.getCommands() == previousCommands, "failed reload replaced the active commands");
							execute(server, server.createCommandSourceStack(), "loaded", "fixed");
							server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "cmdalias add loaded /probe_private updated");
							require(Files.readString(Path.of("config/cmdalias.json")).contains("/probe_private updated"),
								"failed reload lost ownership of the existing alias");
							execute(server, server.createCommandSourceStack(), "loaded", "updated");
							expectSuccessfulReload.set(true);
							server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "reload");
						} catch (Exception | AssertionError error) {
							error.printStackTrace();
							server.halt(false);
						}
					}));
			} catch (Exception | AssertionError failure) {
				server.halt(false);
				throw new IllegalStateException("CMDAlias dedicated server regression failed", failure);
			}
		});
	}

	private void verify(MinecraftServer server) throws Exception {
		checkArgumentSuggestions(server, "at startup");
		var denied = source(server, output, LevelBasedPermissionSet.GAMEMASTER);
		var allowed = source(server, output, LevelBasedPermissionSet.ADMIN);
		execute(server, denied, "oldstatus", "native proxy command");
		var first = probePlayer(server, LevelBasedPermissionSet.GAMEMASTER);
		var second = probePlayer(server, LevelBasedPermissionSet.GAMEMASTER);
		require(ProxyConnect.acquire(first, 0), "initial transfer blocked");
		require(!ProxyConnect.acquire(first, 1_999_999_999L), "cooldown ended early");
		require(ProxyConnect.acquire(second, 1), "cooldown leaked between players");
		require(ProxyConnect.acquire(first, 2_000_000_000L), "cooldown did not expire");
		ProxyConnect.disconnect(first);
		require(ProxyConnect.acquire(first, 2_000_000_001L), "disconnect retained cooldown");
		ProxyConnect.disconnect(first);
		ProxyConnect.disconnect(second);
		Path disabled = Path.of("config/disabled-probe.json");
		Files.writeString(disabled, "{\"aliases\":{\"old\":\"/proxy:status\"}}");
		var disabledManager = new AliasManager(disabled);
		disabledManager.load();
		require(disabledManager.normalizeEntry("proxy:lobby", false) == null, "disabled transfer accepted");
		require(disabledManager.normalizeEntry("@proxy:lobby", false) == null, "internal target accepted");
		require("/proxy:status".equals(disabledManager.normalizeEntry("/proxy:status", false)), "native command rejected");
		Files.writeString(disabled, "{\"aliases\":{\"bad name\":\"/help\"}}");
		disabledManager.load();
		require(!disabledManager.save() && Files.readString(disabled).contains("bad name"), "invalid entry overwritten");
		reject(server, denied, output, "proxyhub");
		reject(server, allowed, output, "proxyhub");
		require(!packetCommands(server, LevelBasedPermissionSet.GAMEMASTER).has("proxyhub"), "proxy alias visible to non-admin");
		require(packetCommands(server, LevelBasedPermissionSet.ADMIN).has("proxyhub"), "proxy alias missing for admin");
		reject(server, denied, output, "cmdalias proxyaccess proxyhub public");
		Path original = Path.of("config/cmdalias.json");
		String beforeMigration = Files.readString(original);
		server.getCommands().performPrefixedCommand(allowed, "cmdalias proxyaccess proxyhub public");
		require(Files.readString(original.resolveSibling("cmdalias.json.bak")).equals(beforeMigration), "incorrect pre-migration backup");
		require(Files.readString(original).contains("@proxy:lobby"), "legacy transfer not migrated");
		require(Files.readString(original).contains("/proxy:status"), "native target changed during migration");
		require(packetCommands(server, LevelBasedPermissionSet.GAMEMASTER).has("proxyhub"), "public proxy alias missing for non-admin");
		reject(server, denied, output, "proxyhub");
		server.getCommands().performPrefixedCommand(allowed, "cmdalias add proxyhub proxy:staff");
		require(!packetCommands(server, LevelBasedPermissionSet.GAMEMASTER).has("proxyhub"), "changed destination inherited public access");
		Path config = Path.of("config/cmdalias.json");
		String initialConfig = Files.readString(config);
		require(!denied.permissions().hasPermission(Permissions.COMMANDS_ADMIN), "gamemaster fixture must not be admin");
		require(allowed.permissions().hasPermission(Permissions.COMMANDS_ADMIN), "admin fixture must have admin permission");
		reject(server, denied, output, "cmdalias list");
		reject(server, denied, output, "cmdalias add forbidden /probe_public");
		reject(server, denied, output, "cmdalias del loaded");
		require(initialConfig.equals(Files.readString(config)), "denied admin commands changed stored aliases");
		reject(server, allowed, output, "cmdalias add invalid proxy:");
		reject(server, allowed, output, "cmdalias add probe_public proxy:other");
		require(initialConfig.equals(Files.readString(config)), "invalid or conflicting proxy alias was saved");
		server.getCommands().performPrefixedCommand(allowed, "cmdalias add namespaced /proxy:status");
		execute(server, denied, "namespaced", "native proxy command");
		String saved = Files.readString(config);
		Files.delete(config);
		Files.createDirectory(config);
		try {
			reject(server, allowed, output, "cmdalias proxyaccess proxyhub public");
			require(!packetCommands(server, LevelBasedPermissionSet.GAMEMASTER).has("proxyhub"), "failed save changed access");
		} finally {
			Files.delete(config);
			Files.writeString(config, saved);
		}
		Path corrupt = config.resolveSibling("corrupt-probe.json");
		Files.writeString(corrupt, "{ broken");
		try {
			var manager = new AliasManager(corrupt);
			manager.load();
			require(!manager.save(), "unreadable config accepted a write");
			require(Files.readString(corrupt).equals("{ broken"), "unreadable config was overwritten");
		} finally {
			Files.delete(corrupt);
		}
		var payload = new ProxyConnect.Connect("lobby");
		net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry.clientboundPlay()
			.register(payload.type(), net.minecraft.network.codec.StreamCodec.unit(payload));
		var buffer = new net.minecraft.network.RegistryFriendlyByteBuf(io.netty.buffer.Unpooled.buffer(), server.registryAccess());
		try {
			var packet = new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(payload);
			net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket.GAMEPLAY_STREAM_CODEC.encode(buffer, packet);
			require(buffer.readIdentifier().equals(payload.type().id()), "wrong proxy channel");
			byte[] data = new byte[buffer.readableBytes()];
			buffer.readBytes(data);
			try (var input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(data))) {
				require(input.readUTF().equals("Connect") && input.readUTF().equals("lobby") && input.read() == -1,
					"wrong proxy wire format");
			}
		} finally {
			buffer.release();
		}
		server.getCommands().performPrefixedCommand(allowed, "cmdalias del probe_public");
		execute(server, denied, "probe_public", "public");
		reject(server, denied, output, "loaded");
		reject(server, denied, output, "wrapper");
		reject(server, allowed, output, "loop");
		execute(server, denied, "open", "public");
		execute(server, denied, "custom", "custom");
		reject(server, allowed, output, "custom");
		execute(server, allowed, "loaded", "fixed");
		execute(server, allowed, "loaded extra", "fixed extra");
		execute(server, allowed, "wrapper", "wrapped");
		execute(server, allowed, "execute run loaded", "fixed");

		server.getCommands().performPrefixedCommand(allowed, "cmdalias add live /probe_private");
		require(Files.readString(config).contains("\"live\""), "admin add did not persist");
		reject(server, denied, output, "live denied");
		execute(server, allowed, "live allowed", "allowed");
		checkSuggestionPackets(server);
		server.getCommands().performPrefixedCommand(allowed, "cmdalias del live");
		require(!Files.readString(config).contains("\"live\""), "admin delete did not persist");
		reject(server, allowed, output, "live deleted");
		require(Files.readString(config).contains("\"loaded\""), "original alias was lost");
	}

	private void checkArgumentSuggestions(MinecraftServer server, String stage) {
		var player = probePlayer(server, LevelBasedPermissionSet.ADMIN);
		var context = new ServerPlayerSuggestionContext(player);
		var serverTree = server.getCommands().suggestionBox();
		require(suggestsCreative(serverTree, context, "probe_late_mode cr"), "target itself must suggest creative");
		require(suggestsCreative(serverTree, context, "savedmode cr"), "saved alias did not suggest creative " + stage);
		var packetTree = SuggestionBox.fromPacket(serverTree.toPacket(player));
		require(suggestsCreative(packetTree, context, "savedmode cr"), "saved alias argument suggestion missing from packet " + stage);
	}

	private static boolean suggestsCreative(SuggestionBox tree, ServerPlayerSuggestionContext context, String input) {
		return tree.parse(input, context).computeSuggestions().join().getList().stream()
			.anyMatch(suggestion -> suggestion.getText().equals("creative"));
	}

	private void checkSuggestionPackets(MinecraftServer server) {
		JsonObject denied = packetCommands(server, LevelBasedPermissionSet.GAMEMASTER);
		JsonObject allowed = packetCommands(server, LevelBasedPermissionSet.ADMIN);
		require(denied.has("open"), "public alias missing from non-admin packet");
		require(!denied.has("loaded") && !denied.has("live"), "restricted alias leaked into non-admin packet");
		require(allowed.has("loaded") && allowed.has("live"), "admin packet missing aliases");
		require(!allowed.has("loop"), "cyclic alias leaked into admin packet");
		require(denied.has("custom") && !allowed.has("custom"), "packet ignored the Fabric permission provider");
	}

	private JsonObject packetCommands(MinecraftServer server, PermissionSet permissions) {
		var player = probePlayer(server, permissions);
		var received = SuggestionBox.fromPacket(server.getCommands().suggestionBox().toPacket(player));
		var parsed = received.parse("open", new ServerPlayerSuggestionContext(player)).parseResults();
		require(!parsed.getReader().canRead() && !parsed.getContext().getNodes().isEmpty(), "public alias was marked restricted in the packet");
		return received.dumpReport().getAsJsonObject().getAsJsonObject("children");
	}

	private static ServerPlayer probePlayer(MinecraftServer server, PermissionSet permissions) {
		return new ServerPlayer(server, server.overworld(), new GameProfile(UUID.randomUUID(), "AliasProbe"), ClientInformation.createDefault()) {
			@Override
			public PermissionSet permissions() {
				return permissions;
			}
		};
	}

	private void reject(MinecraftServer server, CommandSourceStack source, RecordingSource output, String command) {
		int before = executions.size();
		output.messages.clear();
		server.getCommands().performPrefixedCommand(source, command);
		require(executions.size() == before && !output.messages.isEmpty(), "expected rejection of: " + command);
	}

	private void execute(MinecraftServer server, CommandSourceStack source, String command, String expected) {
		int before = executions.size();
		output.messages.clear();
		server.getCommands().performPrefixedCommand(source, command);
		boolean passed = executions.size() == before + 1 && expected.equals(executions.getLast());
		require(passed, "expected execution of: " + command + "; output=" + output.messages + "; calls=" + executions);
	}

	private int record(String argument) {
		executions.add(argument);
		return 1;
	}

	private void require(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
		assertions++;
	}

	private static CommandSourceStack source(MinecraftServer server, RecordingSource output, PermissionSet permissions) {
		return server.createCommandSourceStack().withSource(output).withPermission(permissions);
	}

	private static final class RecordingSource implements CommandSource {
		private final List<String> messages = new ArrayList<>();

		@Override
		public void sendSystemMessage(Component message) { messages.add(message.getString()); }

		@Override
		public boolean acceptsSuccess() { return true; }

		@Override
		public boolean acceptsFailure() { return true; }

		@Override
		public boolean shouldInformAdmins() { return false; }
	}
}
