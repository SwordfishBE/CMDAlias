package net.cmdalias;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Collectors;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

public final class AliasManager {
	private static final Gson GSON = new GsonBuilder()
		.setPrettyPrinting()
		.disableHtmlEscaping()
		.create();

	private final Path configPath;
	private final Map<String, String> aliases = new TreeMap<>();
	private final Set<String> publicProxyAliases = new TreeSet<>();
	private boolean proxyEnabled;
	private boolean configReadable = true;
	private boolean legacyProxyFormat;

	boolean proxyEnabled() {
		return proxyEnabled;
	}

	private final AliasCommandTree<CommandSourceStack> commandTree = createCommandTree();

	private AliasCommandTree<CommandSourceStack> createCommandTree() {
		return new AliasCommandTree<>((context, command) -> {
			if (ProxyTarget.matches(command)) {
				var source = context.getSource();
				String alias = context.getNodes().getFirst().getNode().getName();
				if (!proxyEnabled || !ProxyTarget.isValid(command)
						|| (!publicProxyAliases.contains(alias) && !source.permissions().hasPermission(Permissions.COMMANDS_ADMIN))
						|| !(source.getEntity() instanceof ServerPlayer player)) {
					source.sendFailure(Component.literal("You cannot use this proxy alias."));
					return 0;
				}
				return ProxyConnect.request(player, ProxyTarget.server(command)) ? 1 : 0;
			}
			context.getSource().getServer().getCommands().performPrefixedCommand(context.getSource(), command);
			return 1;
		}, AliasPermissionCheck::wrap, StringArgument.greedyString(), AliasPermissionCheck::parse,
			alias -> !proxyEnabled ? null : publicProxyAliases.contains(alias)
				? net.minecraft.server.permissions.PermissionProviderCheck.ALWAYS_PASS.cast()
				: Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_ADMIN)));
	}

	public AliasManager() {
		this(FabricLoader.getInstance().getConfigDir().resolve(CmdAliasMod.MOD_ID + ".json"));
	}

	AliasManager(Path configPath) {
		this.configPath = configPath;
	}

	public void load() {
		configReadable = true;
		aliases.clear();
		publicProxyAliases.clear();
		proxyEnabled = false;
		legacyProxyFormat = false;

		if (Files.notExists(configPath)) {
			save();
			return;
		}

		try (Reader reader = Files.newBufferedReader(configPath)) {
			StoredAliases storedAliases = GSON.fromJson(reader, StoredAliases.class);
			if (storedAliases == null) {
				throw new JsonParseException("Expected an alias configuration object");
			}
			proxyEnabled = storedAliases.proxyEnabled;
			legacyProxyFormat = proxyEnabled && !storedAliases.explicitProxyTargets;
			if (storedAliases.aliases == null) {
				return;
			}

			storedAliases.aliases.forEach((alias, command) -> {
				String normalizedAlias = normalizeAlias(alias);
				String normalizedCommand = normalizeEntry(command, true);
				if (command != null && storedAliases.publicProxyAliases != null
						&& storedAliases.publicProxyAliases.contains(normalizedAlias)
						&& command.trim().startsWith("/proxy:")) {
					String legacyTarget = "@" + command.trim().substring(1);
					if (ProxyTarget.isValid(legacyTarget)) normalizedCommand = legacyTarget;
				}
				if (normalizedAlias == null || normalizedCommand == null || aliases.containsKey(normalizedAlias)) {
					configReadable = false;
					CmdAliasMod.LOGGER.warn("Invalid or duplicate alias '{}'; configuration writes disabled until repaired", alias);
					return;
				}

				aliases.put(normalizedAlias, normalizedCommand);
			});
			if (storedAliases.publicProxyAliases != null) {
				for (String alias : storedAliases.publicProxyAliases) {
					if (isDirectProxyAlias(alias)) {
						publicProxyAliases.add(alias);
					}
				}
			}
		} catch (IOException | JsonParseException exception) {
			configReadable = false;
			CmdAliasMod.LOGGER.error("Failed to load alias config from {}", configPath, exception);
		}
	}

	boolean save() {
		if (!configReadable) {
			return false;
		}
		Path temporary = null;
		try {
			Files.createDirectories(configPath.getParent());
			temporary = Files.createTempFile(configPath.getParent(), "cmdalias-", ".tmp");
			try (Writer writer = Files.newBufferedWriter(temporary)) {
				GSON.toJson(new StoredAliases(new LinkedHashMap<>(aliases), proxyEnabled, new TreeSet<>(publicProxyAliases)), writer);
			}
			if (Files.exists(configPath)) {
				if (!Files.isRegularFile(configPath)) throw new IOException("Expected a regular config file");
				Path backup = configPath.resolveSibling(configPath.getFileName() + ".bak");
				Path copy = Files.createTempFile(configPath.getParent(), "cmdalias-backup-", ".tmp");
				try {
					Files.copy(configPath, copy, StandardCopyOption.REPLACE_EXISTING);
					Files.move(copy, backup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				} finally {
					Files.deleteIfExists(copy);
				}
			}
			Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			return true;
		} catch (IOException | com.google.gson.JsonIOException exception) {
			CmdAliasMod.LOGGER.error("Failed to save alias config to {}", configPath, exception);
			return false;
		} finally {
			if (temporary != null) {
				try {
					Files.deleteIfExists(temporary);
				} catch (IOException exception) {
					CmdAliasMod.LOGGER.warn("Failed to remove temporary config {}", temporary, exception);
				}
			}
		}
	}

	private boolean persist(CommandSourceStack source, String alias, String previous, boolean wasPublic) {
		if (save()) {
			return true;
		}
		if (previous == null) aliases.remove(alias);
		else aliases.put(alias, previous);
		if (wasPublic) publicProxyAliases.add(alias);
		else publicProxyAliases.remove(alias);
		source.sendFailure(Component.literal("Alias change not applied: the configuration could not be saved."));
		return false;
	}

	public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(buildAdminCommand());
		// Resource loading can fail after registration, so keep its draft separate from the live tree.
		createCommandTree().attach(dispatcher, aliases);
	}

	public void setServer(MinecraftServer server) {
		if (legacyProxyFormat) {
			// Wait for late mod registrations before interpreting ambiguous legacy targets.
			var root = ((CommandTreeAccess) server.getCommands()).cmdalias$dispatcher().getRoot();
			aliases.replaceAll((alias, command) -> {
				if (!command.startsWith("/proxy:")) return command;
				String literal = command.substring(1);
				return ProxyTarget.isValid("@" + literal) && root.getChild(literal) == null ? "@" + literal : command;
			});
			legacyProxyFormat = false;
		}
		rebuildAliases(server);
		syncCommands(server);
	}

	public void clearServer() {
		commandTree.clear();
	}

	private LiteralArgumentBuilder<CommandSourceStack> buildAdminCommand() {
		var command = Commands.literal("cmdalias")
			.requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_ADMIN)))
			.then(Commands.literal("add")
				.then(Commands.argument("alias", StringArgument.word())
					.then(Commands.argument("command", StringArgument.greedyString())
						.executes(context -> addAlias(
							context,
							StringArgument.getString(context, "alias"),
							StringArgument.getString(context, "command")
						)))))
			.then(Commands.literal("del")
				.then(Commands.argument("alias", StringArgument.word())
					.suggests(SuggestionProviders.serverOnly((server, context, builder) -> suggestAliases(builder)))
					.executes(context -> deleteAlias(context, StringArgument.getString(context, "alias")))))
			.then(Commands.literal("list")
				.executes(this::listAliases));
		if (proxyEnabled) {
			command.then(Commands.literal("proxyaccess")
				.then(Commands.argument("alias", StringArgument.word())
					.then(Commands.literal("public").executes(context -> setProxyAccess(context, true)))
					.then(Commands.literal("admin").executes(context -> setProxyAccess(context, false)))));
		}
		return command;
	}

	private boolean isDirectProxyAlias(String alias) {
		String target = alias == null ? null : aliases.get(alias);
		return target != null && ProxyTarget.isValid(target);
	}

	private int setProxyAccess(CommandContext<CommandSourceStack> context, boolean publicAccess) {
		var source = context.getSource();
		String alias = normalizeAlias(StringArgument.getString(context, "alias"));
		if (!proxyEnabled || !isDirectProxyAlias(alias)) {
			source.sendFailure(Component.literal("Select a configured proxy alias."));
			return 0;
		}
		MinecraftServer server = source.getServer();
		commandTree.bind(((CommandTreeAccess) server.getCommands()).cmdalias$dispatcher());
		if (commandTree.hasConflict(alias)) {
			source.sendFailure(Component.literal("Another command owns this alias name."));
			return 0;
		}
		boolean wasPublic = publicProxyAliases.contains(alias);
		if (publicAccess) {
			publicProxyAliases.add(alias);
		} else {
			publicProxyAliases.remove(alias);
		}
		if (!persist(source, alias, aliases.get(alias), wasPublic)) return 0;
		rebuildAliases(server);
		syncCommands(server);
		source.sendSuccess(() -> Component.literal("Proxy alias access updated."), true);
		return 1;
	}

	private int addAlias(CommandContext<CommandSourceStack> context, String aliasInput, String commandInput) {
		if (!commandTree.isReady()) {
			context.getSource().sendFailure(Component.literal("Command dispatcher is not ready yet."));
			return 0;
		}

		String alias = normalizeAlias(aliasInput);
		if (alias == null) {
			context.getSource().sendFailure(Component.literal("Alias names may only contain lowercase letters, numbers, underscores, or dashes."));
			return 0;
		}

		String command = normalizeEntry(commandInput, false);
		if (command == null) {
			context.getSource().sendFailure(Component.literal("Provide a command or a valid proxy:<server> target."));
			return 0;
		}

		MinecraftServer server = context.getSource().getServer();
		commandTree.bind(((CommandTreeAccess) server.getCommands()).cmdalias$dispatcher());
		boolean replacingExistingAlias = aliases.containsKey(alias);
		if (commandTree.hasConflict(alias)) {
			context.getSource().sendFailure(Component.literal("Cannot register '/" + alias + "' because another command already uses that name."));
			return 0;
		}

		if (wouldCreateLoop(alias, command)) {
			context.getSource().sendFailure(Component.literal("That alias would create a loop."));
			return 0;
		}

		boolean wasPublic = publicProxyAliases.contains(alias);
		String previous = aliases.put(alias, command);
		if (!command.equals(previous)) {
			publicProxyAliases.remove(alias);
		}
		if (!persist(context.getSource(), alias, previous, wasPublic)) return 0;
		rebuildAliases(server);
		syncCommands(server);

		String action = replacingExistingAlias ? "Updated" : "Added";
		context.getSource().sendSuccess(() -> Component.literal(action + " alias '/" + alias + "' -> '" + displayTarget(command) + "'."), true);
		return 1;
	}

	private int deleteAlias(CommandContext<CommandSourceStack> context, String aliasInput) {
		String alias = normalizeAlias(aliasInput);
		if (alias == null || !aliases.containsKey(alias)) {
			context.getSource().sendFailure(Component.literal("Unknown alias: " + aliasInput));
			return 0;
		}

		MinecraftServer server = context.getSource().getServer();
		String previous = aliases.remove(alias);
		boolean wasPublic = publicProxyAliases.remove(alias);
		if (!persist(context.getSource(), alias, previous, wasPublic)) return 0;
		rebuildAliases(server);
		syncCommands(server);

		context.getSource().sendSuccess(() -> Component.literal("Deleted alias '/" + alias + "'."), true);
		return 1;
	}

	private int listAliases(CommandContext<CommandSourceStack> context) {
		if (aliases.isEmpty()) {
			context.getSource().sendSuccess(() -> Component.literal("No aliases are configured."), false);
			return 1;
		}

		String joined = aliases.entrySet().stream()
			.map(entry -> "/" + entry.getKey() + " -> " + displayTarget(entry.getValue()))
			.collect(Collectors.joining(", "));
		context.getSource().sendSuccess(() -> Component.literal(joined), false);
		return aliases.size();
	}

	private CompletableFuture<Suggestions> suggestAliases(SuggestionsBuilder builder) {
		return SuggestionContext.suggest(aliases.keySet(), builder);
	}

	private void rebuildAliases(MinecraftServer server) {
		CommandTreeAccess commands = (CommandTreeAccess) server.getCommands();
		commandTree.bind(commands.cmdalias$dispatcher());
		commandTree.rebuild(aliases);
		commands.cmdalias$refresh();
	}

	private void syncCommands(MinecraftServer server) {

		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			server.getCommands().sendCommands(player);
		}
	}

	private boolean wouldCreateLoop(String alias, String command) {
		Map<String, String> testAliases = new TreeMap<>(aliases);
		testAliases.put(alias, command);
		String currentAlias = alias;
		String currentCommand = command;

		for (int i = 0; i <= testAliases.size(); i++) {
			String firstToken = extractFirstToken(currentCommand);
			if (firstToken == null) {
				return false;
			}

			if (firstToken.equals(currentAlias)) {
				return true;
			}

			currentCommand = testAliases.get(firstToken);
			if (currentCommand == null) {
				return false;
			}
		}

		return true;
	}

	private String extractFirstToken(String command) {
		String normalized = normalizeCommand(command);
		if (normalized == null) {
			return null;
		}

		String withoutSlash = normalized.substring(1);
		int spaceIndex = withoutSlash.indexOf(' ');
		return spaceIndex >= 0 ? withoutSlash.substring(0, spaceIndex) : withoutSlash;
	}

	private String normalizeAlias(String alias) {
		if (alias == null) {
			return null;
		}

		String normalized = alias.trim().toLowerCase(Locale.ROOT);
		if (normalized.isEmpty() || !normalized.matches("[a-z0-9_-]+")) {
			return null;
		}

		return normalized;
	}

	private String normalizeCommand(String command) {
		if (command == null) {
			return null;
		}

		String normalized = command.trim();
		if (normalized.isEmpty()) {
			return null;
		}

		return normalized.startsWith("/") ? normalized : "/" + normalized;
	}

	String normalizeEntry(String command, boolean fromConfig) {
		if (command != null) {
			String value = command.trim();
			if (ProxyTarget.matches(value)) return fromConfig && ProxyTarget.isValid(value) ? value : null;
			if (value.startsWith("proxy:")) {
				if (!fromConfig && !proxyEnabled) return null;
				String target = "@" + value;
				if (ProxyTarget.isValid(target)) return target;
				if (!fromConfig || !value.contains(" ")) return null;
			}
		}
		return normalizeCommand(command);
	}

	private String displayTarget(String command) {
		return ProxyTarget.matches(command) ? command.substring(1) : command;
	}

	private static final class StoredAliases {
		@SerializedName("aliases")
		private final Map<String, String> aliases;

		@SerializedName("proxy_enabled")
		private final boolean proxyEnabled;
		@SerializedName("explicit_proxy_targets")
		private final boolean explicitProxyTargets;
		@SerializedName("public_proxy_aliases")
		private final Set<String> publicProxyAliases;

		private StoredAliases(Map<String, String> aliases, boolean proxyEnabled, Set<String> publicProxyAliases) {
			this.aliases = aliases;
			this.proxyEnabled = proxyEnabled;
			this.explicitProxyTargets = true;
			this.publicProxyAliases = publicProxyAliases;
		}
	}
}
