package net.cmdalias;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

public final class AliasManager {
	private static final Gson GSON = new GsonBuilder()
		.setPrettyPrinting()
		.disableHtmlEscaping()
		.create();
	private static final List<String> COMMAND_NODE_MAPS = List.of("children", "literals", "arguments");

	private final Path configPath = FabricLoader.getInstance().getConfigDir().resolve(CmdAliasMod.MOD_ID + ".json");
	private final Map<String, String> aliases = new TreeMap<>();
	static boolean proxyTransferMessage = true;

	private CommandDispatcher<CommandSourceStack> dispatcher;
	private MinecraftServer server;

	public void load() {
		aliases.clear();

		if (Files.notExists(configPath)) {
			save();
			return;
		}

		try (Reader reader = Files.newBufferedReader(configPath)) {
			StoredAliases storedAliases = GSON.fromJson(reader, StoredAliases.class);
			if (storedAliases != null && storedAliases.proxyTransferMessage != null) {
				proxyTransferMessage = storedAliases.proxyTransferMessage;
			}
			if (storedAliases == null || storedAliases.aliases == null) {
				return;
			}

			storedAliases.aliases.forEach((alias, command) -> {
				String normalizedAlias = normalizeAlias(alias);
				String normalizedCommand = normalizeCommand(command);
				if (normalizedAlias == null || normalizedCommand == null) {
					CmdAliasMod.LOGGER.warn("Skipping invalid alias entry '{}' from config", alias);
					return;
				}

				aliases.put(normalizedAlias, normalizedCommand);
			});
		} catch (IOException | JsonParseException exception) {
			CmdAliasMod.LOGGER.error("Failed to load alias config from {}", configPath, exception);
		}
	}

	public void save() {
		try {
			Files.createDirectories(configPath.getParent());
			try (Writer writer = Files.newBufferedWriter(configPath)) {
				GSON.toJson(new StoredAliases(new LinkedHashMap<>(aliases), proxyTransferMessage), writer);
			}
		} catch (IOException exception) {
			CmdAliasMod.LOGGER.error("Failed to save alias config to {}", configPath, exception);
		}
	}

	public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		this.dispatcher = dispatcher;
		dispatcher.register(buildAdminCommand());
		registerAliases();
	}

	public void setServer(MinecraftServer server) {
		CommandDispatcher<CommandSourceStack> currentDispatcher = server.getCommands().getDispatcher();
		boolean dispatcherChanged = this.dispatcher != currentDispatcher;
		this.server = server;
		this.dispatcher = currentDispatcher;
		if (dispatcherChanged) {
			registerAliases();
		}
		syncCommands();
	}

	public void clearServer() {
		server = null;
	}

	private LiteralArgumentBuilder<CommandSourceStack> buildAdminCommand() {
		return Commands.literal("cmdalias")
			.requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
			.then(Commands.literal("add")
				.then(Commands.argument("alias", StringArgumentType.word())
					.then(Commands.argument("command", StringArgumentType.greedyString())
						.executes(context -> addAlias(
							context,
							StringArgumentType.getString(context, "alias"),
							StringArgumentType.getString(context, "command")
						)))))
			.then(Commands.literal("del")
				.then(Commands.argument("alias", StringArgumentType.word())
					.suggests(this::suggestAliases)
					.executes(context -> deleteAlias(context, StringArgumentType.getString(context, "alias")))))
			.then(Commands.literal("list")
				.executes(this::listAliases));
	}

	private int addAlias(CommandContext<CommandSourceStack> context, String aliasInput, String commandInput) {
		if (dispatcher == null) {
			context.getSource().sendFailure(Component.literal("Command dispatcher is not ready yet."));
			return 0;
		}

		String alias = normalizeAlias(aliasInput);
		if (alias == null) {
			context.getSource().sendFailure(Component.literal("Alias names may only contain lowercase letters, numbers, underscores, or dashes."));
			return 0;
		}

		String command = normalizeCommand(commandInput);
		if (command == null) {
			context.getSource().sendFailure(Component.literal("The target command cannot be empty."));
			return 0;
		}

		String proxyServer = ProxyConnect.proxyServer(command);
		if (proxyServer != null && !ProxyConnect.isValidServerName(proxyServer)) {
			context.getSource().sendFailure(Component.literal("Invalid proxy server name: " + proxyServer));
			return 0;
		}

		CommandNode<CommandSourceStack> existingNode = dispatcher.getRoot().getChild(alias);
		boolean replacingExistingAlias = aliases.containsKey(alias);
		if (existingNode != null && !replacingExistingAlias) {
			context.getSource().sendFailure(Component.literal("Cannot register '/" + alias + "' because another command already uses that name."));
			return 0;
		}

		if (wouldCreateLoop(alias, command)) {
			context.getSource().sendFailure(Component.literal("That alias would create a loop."));
			return 0;
		}

		if (replacingExistingAlias) {
			removeAliasNode(alias);
		}

		aliases.put(alias, command);
		registerAliasNodeIfPossible(alias);
		save();
		syncCommands();

		String action = replacingExistingAlias ? "Updated" : "Added";
		context.getSource().sendSuccess(() -> Component.literal(action + " alias '/" + alias + "' -> '" + command + "'."), true);
		return 1;
	}

	private int deleteAlias(CommandContext<CommandSourceStack> context, String aliasInput) {
		String alias = normalizeAlias(aliasInput);
		if (alias == null || !aliases.containsKey(alias)) {
			context.getSource().sendFailure(Component.literal("Unknown alias: " + aliasInput));
			return 0;
		}

		aliases.remove(alias);
		removeAliasNode(alias);
		save();
		syncCommands();

		context.getSource().sendSuccess(() -> Component.literal("Deleted alias '/" + alias + "'."), true);
		return 1;
	}

	private int listAliases(CommandContext<CommandSourceStack> context) {
		if (aliases.isEmpty()) {
			context.getSource().sendSuccess(() -> Component.literal("No aliases are configured."), false);
			return 1;
		}

		String joined = aliases.entrySet().stream()
			.map(entry -> {
				String proxyServer = ProxyConnect.proxyServer(entry.getValue());
				return "/" + entry.getKey() + " -> " + (proxyServer != null ? "[proxy] " + proxyServer : entry.getValue());
			})
			.reduce((left, right) -> left + ", " + right)
			.orElse("");
		context.getSource().sendSuccess(() -> Component.literal(joined), false);
		return aliases.size();
	}

	private void registerAliasNodeIfPossible(String alias) {
		if (dispatcher == null) {
			return;
		}

		if (dispatcher.getRoot().getChild(alias) != null) {
			CmdAliasMod.LOGGER.warn("Skipping alias '/{}' because the command name is already taken", alias);
			return;
		}

		String proxyServer = ProxyConnect.proxyServer(aliases.get(alias));
		if (proxyServer != null) {
			dispatcher.register(Commands.literal(alias)
				.executes(context -> executeProxyAlias(context, alias, proxyServer)));
			return;
		}

		AliasTarget target = findAliasTarget(aliases.get(alias));
		if (target != null) {
			dispatcher.register(buildAliasTree(alias, aliases.get(alias), target));
			return;
		}

		dispatcher.register(Commands.literal(alias)
			.executes(context -> executeAlias(context, alias, null))
			.then(Commands.argument("arguments", StringArgumentType.greedyString())
				.executes(context -> executeAlias(context, alias, StringArgumentType.getString(context, "arguments")))));
	}

	private int executeAlias(CommandContext<CommandSourceStack> context, String alias, String extraArguments) {
		String command = aliases.get(alias);
		if (command == null) {
			context.getSource().sendFailure(Component.literal("Alias '/" + alias + "' no longer exists."));
			return 0;
		}

		context.getSource().getServer().getCommands().performPrefixedCommand(context.getSource(), resolveCommand(command, extraArguments));
		return 1;
	}

	private int executeProxyAlias(CommandContext<CommandSourceStack> context, String alias, String proxyServer) {
		if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
			context.getSource().sendFailure(Component.literal("Proxy alias '/" + alias + "' can only be used by a player."));
			return 0;
		}

		if (!ProxyConnect.send(player, proxyServer)) {
			context.getSource().sendFailure(Component.literal("Invalid proxy server name for alias '/" + alias + "'."));
			return 0;
		}

		return 1;
	}

	private String resolveCommand(String baseCommand, String extraArguments) {
		if (extraArguments == null || extraArguments.isBlank()) {
			return baseCommand;
		}

		return baseCommand + " " + extraArguments.trim();
	}

	private void registerAliases() {
		aliases.keySet().forEach(this::registerAliasNodeIfPossible);
	}

	private LiteralArgumentBuilder<CommandSourceStack> buildAliasTree(String alias, String baseCommand, AliasTarget target) {
		CommandNode<CommandSourceStack> targetNode = target.node();
		LiteralArgumentBuilder<CommandSourceStack> aliasBuilder = Commands.literal(alias)
			.requires(target.requirement())
			.executes(context -> executeAliasedInput(context, alias, baseCommand));

		for (CommandNode<CommandSourceStack> child : targetNode.getChildren()) {
			aliasBuilder.then(cloneAliasNode(child, alias, baseCommand, target.requirement()));
		}

		return aliasBuilder;
	}

	private ArgumentBuilder<CommandSourceStack, ?> cloneAliasNode(CommandNode<CommandSourceStack> node, String alias, String baseCommand, Predicate<CommandSourceStack> inheritedRequirement) {
		Predicate<CommandSourceStack> combinedRequirement = inheritedRequirement.and(node.getRequirement());
		ArgumentBuilder<CommandSourceStack, ?> builder = createAliasBuilder(node)
			.requires(combinedRequirement)
			.executes(context -> executeAliasedInput(context, alias, baseCommand));

		for (CommandNode<CommandSourceStack> child : node.getChildren()) {
			builder.then(cloneAliasNode(child, alias, baseCommand, combinedRequirement));
		}

		return builder;
	}

	private ArgumentBuilder<CommandSourceStack, ?> createAliasBuilder(CommandNode<CommandSourceStack> node) {
		if (node instanceof LiteralCommandNode<CommandSourceStack> literalNode) {
			return Commands.literal(literalNode.getLiteral());
		}

		if (node instanceof ArgumentCommandNode<CommandSourceStack, ?> argumentNode) {
			return createRequiredArgumentBuilder(argumentNode);
		}

		throw new IllegalArgumentException("Unsupported command node type for alias cloning: " + node.getClass().getName());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private RequiredArgumentBuilder<CommandSourceStack, ?> createRequiredArgumentBuilder(ArgumentCommandNode<CommandSourceStack, ?> argumentNode) {
		RequiredArgumentBuilder<CommandSourceStack, ?> builder = RequiredArgumentBuilder.argument(argumentNode.getName(), (ArgumentType) argumentNode.getType());
		SuggestionProvider<CommandSourceStack> suggestions = (SuggestionProvider<CommandSourceStack>) argumentNode.getCustomSuggestions();
		if (suggestions != null) {
			builder.suggests(suggestions);
		}

		return builder;
	}

	private int executeAliasedInput(CommandContext<CommandSourceStack> context, String alias, String baseCommand) {
		String input = Commands.trimOptionalPrefix(context.getInput()).trim();
		String suffix = input.length() > alias.length() ? input.substring(alias.length()).trim() : "";
		String resolvedCommand = suffix.isEmpty() ? baseCommand : baseCommand + " " + suffix;
		context.getSource().getServer().getCommands().performPrefixedCommand(context.getSource(), resolvedCommand);
		return 1;
	}

	private AliasTarget findAliasTarget(String command) {
		String normalized = normalizeCommand(command);
		if (normalized == null || dispatcher == null) {
			return null;
		}

		CommandNode<CommandSourceStack> currentNode = dispatcher.getRoot();
		Predicate<CommandSourceStack> requirement = source -> true;
		String withoutSlash = normalized.substring(1);
		for (String token : withoutSlash.split(" ")) {
			if (token.isBlank()) {
				continue;
			}

			CommandNode<CommandSourceStack> nextNode = currentNode.getChild(token);
			if (nextNode == null) {
				return null;
			}

			requirement = requirement.and(nextNode.getRequirement());
			currentNode = nextNode;
		}

		return new AliasTarget(currentNode, requirement);
	}

	private CompletableFuture<Suggestions> suggestAliases(CommandContext<CommandSourceStack> context, SuggestionsBuilder builder) {
		return SharedSuggestionProvider.suggest(aliases.keySet(), builder);
	}

	private void syncCommands() {
		if (server == null) {
			return;
		}

		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			server.getCommands().sendCommands(player);
		}
	}

	private void removeAliasNode(String alias) {
		if (dispatcher == null) {
			return;
		}

		RootCommandNode<CommandSourceStack> root = dispatcher.getRoot();
		for (String fieldName : COMMAND_NODE_MAPS) {
			try {
				Field field = CommandNode.class.getDeclaredField(fieldName);
				field.setAccessible(true);
				@SuppressWarnings("unchecked")
				Map<String, CommandNode<CommandSourceStack>> nodes = (Map<String, CommandNode<CommandSourceStack>>) field.get(root);
				nodes.remove(alias);
			} catch (ReflectiveOperationException exception) {
				throw new IllegalStateException("Failed to remove alias command node '" + alias + "'", exception);
			}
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

	private static final class StoredAliases {
		@SerializedName("aliases")
		private final Map<String, String> aliases;
		@SerializedName("proxy_transfer_message")
		private final Boolean proxyTransferMessage;

		private StoredAliases(Map<String, String> aliases, boolean proxyTransferMessage) {
			this.aliases = aliases;
			this.proxyTransferMessage = proxyTransferMessage;
		}
	}

	private record AliasTarget(CommandNode<CommandSourceStack> node, Predicate<CommandSourceStack> requirement) {
	}
}
