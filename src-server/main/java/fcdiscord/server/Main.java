package fcdiscord.server;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import fcdiscord.Config;
import fcdiscord.server.update.ModIndex;
import fcdiscord.server.update.ModUpdateHandler;
import org.javacord.api.DiscordApi;
import org.javacord.api.DiscordApiBuilder;
import org.javacord.api.entity.channel.ServerChannel;
import org.javacord.api.entity.channel.TextChannel;
import org.javacord.api.entity.intent.Intent;
import org.javacord.api.entity.message.MessageFlag;
import org.javacord.api.entity.permission.PermissionType;
import org.javacord.api.entity.server.Server;
import org.javacord.api.event.message.MessageCreateEvent;
import org.javacord.api.event.message.reaction.ReactionAddEvent;
import org.javacord.api.event.server.ServerBecomesAvailableEvent;
import org.javacord.api.interaction.SlashCommand;
import org.javacord.api.interaction.SlashCommandInteraction;
import org.javacord.api.listener.message.MessageCreateListener;
import org.javacord.api.listener.message.reaction.ReactionAddListener;
import org.javacord.api.listener.server.ServerBecomesAvailableListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {
	private static final Logger logger = LoggerFactory.getLogger(Main.class);
	public static Config config;

	public static void main(String[] args) throws IOException {
		Path configFile = Paths.get(args.length == 0 ? "config.properties" : args[0]);
		config = Config.createForFile(configFile, false, false);

		if (!config.isValidForApiServer() && !config.isValidForUpdateHandler()) {
			logger.error("Missing config entries");
			System.exit(1);
		}

		ApiServer apiServer;

		if (config.isValidForApiServer()) {
			apiServer = new ApiServer(config.getServerApiAddress(), config.getApiPassword());
		} else {
			apiServer = null;
		}

		Handler handler;

		if (config.isValidForUpdateHandler()) {
			handler = new Handler(config.getGuildId(), config.getInstances());
		} else {
			handler = null;
		}

		DiscordApi api = new DiscordApiBuilder()
				.setWaitForUsersOnStartup(true)
				.setIntents(
						Intent.GUILDS,
						Intent.GUILD_MEMBERS,
						Intent.GUILD_MESSAGES,
						Intent.GUILD_MESSAGE_REACTIONS,
						Intent.DIRECT_MESSAGES,
						Intent.DIRECT_MESSAGE_REACTIONS,
						Intent.MESSAGE_CONTENT,
						Intent.GUILD_EMOJIS
				)
				.setToken(config.getToken())
				.addServerBecomesAvailableListener(handler)
				.addMessageCreateListener(handler)
				.addReactionAddListener(handler)
				.login()
				.join();

		Server server = api.getServerById(config.getGuildId()).orElse(null);

		if (server != null) {
			handler.init(server);
			if (apiServer != null) apiServer.setServer(server);
		}
	}

	private static class Handler implements ServerBecomesAvailableListener, MessageCreateListener, ReactionAddListener {
		Handler(long guildId, Collection<Config.Instance> instances) throws IOException {
			this.guildId = guildId;
			this.instanceMap = new HashMap<>(instances.size());

			for (Config.Instance instance : instances) {
				if (!Files.exists(instance.getBaseDir().resolve("servermods"))) {
					Files.createDirectories(instance.getBaseDir());
				}

				instanceMap.put(instance.getChannelId(), instance);
				ModIndex.instance().indexPath(instance.getChannelId(), instance.getBaseDir());
			}
		}

		synchronized void init(Server server) {
			if (initialized) return;
			initialized = true;

			SlashCommand.with("approveall", "approve all mods")
			.setDefaultEnabledForPermissions(EnumSet.of(PermissionType.ADMINISTRATOR))
			.createForServer(server)
			.thenCompose(cmd -> {
				logger.info("approveAll command created");

				cmd.getApi().addSlashCommandCreateListener(event -> {
					SlashCommandInteraction interaction = event.getSlashCommandInteractionWithCommandId(cmd.getId()).orElse(null);
					if (interaction == null) return;

					TextChannel channel = interaction.getChannel().orElseThrow();
					Config.Instance instance = instanceMap.get(channel.getId());

					if (instance == null) {
						interaction.createImmediateResponder().setContent("invalid channel").setFlags(MessageFlag.EPHEMERAL).respond();
						return;
					}

					interaction.respondLater()
					.thenCompose(resp -> {
						resp.setContent("fetching messages...").setFlags(MessageFlag.EPHEMERAL).update();

						return channel.getMessagesWhile(ModUpdateHandler::triggerMessage)
								.thenCompose(msgs -> interaction.createFollowupMessageBuilder().setContent("processing %d messages".formatted(msgs.size())).setFlags(MessageFlag.EPHEMERAL).send()
										.thenApply(ignore -> msgs))
								.thenCompose(messages -> ModUpdateHandler.processMessages(messages, instance.getBaseDir()));
					})
					.whenComplete((res, exc) -> {
						if (exc != null) logger.error("error creating approveAll command: {}", exc.toString());
						interaction.createFollowupMessageBuilder().setContent(exc == null ? "done" : "error: ".concat(exc.toString())).setFlags(MessageFlag.EPHEMERAL).send();
					});
				});

				return CompletableFuture.completedFuture(null);
			})
			.exceptionally(exc -> {
				logger.error("error creating approveAll command: {}", exc.toString());
				return null;
			});

			logger.info("Instances:");

			for (Config.Instance instance : instanceMap.values()) {
				ServerChannel channel = server.getChannelById(instance.getChannelId()).orElse(null);

				logger.info("  {}: {}", channel != null ? "#"+channel.getName() : "missing:"+instance.getChannelId(), instance.getBaseDir());
			}

			logger.info("Ready");
		}

		@Override
		public void onServerBecomesAvailable(ServerBecomesAvailableEvent event) {
			Server server = event.getServer();
			if (server.getId() != guildId) return;

			init(server);
		}

		@Override
		public void onMessageCreate(MessageCreateEvent event) {
			Server server = event.getServer().orElse(null);
			if (server == null || server.getId() != guildId) return;

			Config.Instance instance = instanceMap.get(event.getChannel().getId());

			if (instance != null) {
				ModUpdateHandler.handleMessage(event.getMessage(), instance.getBaseDir());
			}
		}

		@Override
		public void onReactionAdd(ReactionAddEvent event) {
			Server server = event.getServer().orElse(null);
			if (server == null || server.getId() != guildId) return;

			Config.Instance instance = instanceMap.get(event.getChannel().getId());

			if (instance != null) {
				event.requestReaction().thenCompose(reaction -> {
					if (reaction.isPresent()) {
						return event.requestUser().thenAccept(user -> ModUpdateHandler.handleReaction(reaction.orElseThrow(), user, instance.getBaseDir()));
					} else {
						return CompletableFuture.completedFuture(null);
					}
				})
				.exceptionally(exc -> {
					logger.error("error handling reaction addition: {}", exc.toString());
					return null;
				});
			}
		}

		private final long guildId;
		private final Map<Long, Config.Instance> instanceMap;

		private boolean initialized;
	}
}
