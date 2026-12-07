package com.melon.melontitles;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.Command;
import de.erdbeerbaerlp.dcintegration.common.DiscordIntegration;
import de.erdbeerbaerlp.dcintegration.common.storage.linking.LinkManager;
import de.erdbeerbaerlp.dcintegration.common.storage.linking.PlayerLink;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Mod("melontitles")
public class MelonTitlesMod {
    public static final Logger LOGGER = LoggerFactory.getLogger("MelonTitles");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final String CURRENT_VERSION = "1.0.2";
    private static final String GITHUB_REPO = "9riscei/Melon-Titles";

    private static final Path RULES_FILE = FMLPaths.CONFIGDIR.get().resolve("melon-titles-rules.json");
    private static final Path CACHE_FILE = FMLPaths.CONFIGDIR.get().resolve("melon-titles-cache.json");

    private static final Map<UUID, Component> ACTIVE_PREFIXES = new ConcurrentHashMap<>();
    private static RulesConfig rulesConfig = new RulesConfig();

    public MelonTitlesMod() {
        MinecraftForge.EVENT_BUS.register(this);
        loadRules();
        loadCacheFromDisk();
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        CompletableFuture.runAsync(() -> {
            checkForModUpdate();

            try {
                for (int attempt = 1; attempt <= 20; attempt++) {
                    Thread.sleep(3000); // Check every 3s (up to 60s total)
                    if (DiscordIntegration.INSTANCE != null
                            && DiscordIntegration.INSTANCE.getJDA() != null
                            && DiscordIntegration.INSTANCE.getJDA().getStatus() == JDA.Status.CONNECTED) {
                        syncAllPlayersFromDiscord();
                        return;
                    }
                }
                LOGGER.warn("Timed out waiting for Discord Integration JDA after 60s; keeping existing disk cache.");
            } catch (Exception e) {
                LOGGER.error("Failed startup Discord title sync", e);
            }
        });
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
            Commands.literal("melontitles")
                .requires(src -> src.hasPermission(2)) // OP / Staff level 2+
                .then(Commands.literal("sync").executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Component.literal("Syncing Discord titles in background..."), true);
                    CompletableFuture.runAsync(() -> {
                        loadRules();
                        syncAllPlayersFromDiscord();
                        ctx.getSource().sendSuccess(() -> Component.literal("Discord titles synced & saved to cache!"), true);
                    });
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("reload").executes(ctx -> {
                    loadRules();
                    loadCacheFromDisk();
                    ctx.getSource().sendSuccess(() -> Component.literal("Reloaded MelonTitles files from disk!"), true);
                    return Command.SINGLE_SUCCESS;
                }))
        );
    }

    @SubscribeEvent
    public void onNameFormat(PlayerEvent.NameFormat event) {
        UUID uuid = event.getEntity().getUUID();
        Component prefix = ACTIVE_PREFIXES.get(uuid);

        if (prefix != null) {
            MutableComponent prefixedName = Component.empty()
                .append(prefix)
                .append(event.getDisplayname());
            event.setDisplayname(prefixedName);
        }
    }


    public static void checkForModUpdate() {
        try {
            HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://github.com" + GITHUB_REPO + "/releases/latest"))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "MelonTitles-Updater")
                .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return;

            JsonObject release = GSON.fromJson(resp.body(), JsonObject.class);
            String latestTag = release.get("tag_name").getAsString().replace("v", "");

            if (!latestTag.equals(CURRENT_VERSION)) {
                JsonArray assets = release.getAsJsonArray("assets");
                for (int i = 0; i < assets.size(); i++) {
                    JsonObject asset = assets.get(i).getAsJsonObject();
                    String fileName = asset.get("name").getAsString();

                    if (fileName.endsWith(".jar") && !fileName.endsWith("-sources.jar")) {
                        String downloadUrl = asset.get("browser_download_url").getAsString();
                        Path modsDir = FMLPaths.MODSDIR.get();
                        Path targetJar = modsDir.resolve(fileName);

                        LOGGER.info("Downloading MelonTitles update {} from GitHub...", latestTag);
                        HttpRequest dlReq = HttpRequest.newBuilder().uri(URI.create(downloadUrl)).build();
                        HttpResponse<InputStream> dlResp = client.send(dlReq, HttpResponse.BodyHandlers.ofInputStream());

                        Files.copy(dlResp.body(), targetJar, StandardCopyOption.REPLACE_EXISTING);

                        try (var stream = Files.list(modsDir)) {
                            stream.filter(p -> {
                                String name = p.getFileName().toString();
                                return name.startsWith("melontitles-") && name.endsWith(".jar") && !name.equals(fileName);
                            }).forEach(oldJar -> {
                                try { Files.deleteIfExists(oldJar); } catch (Exception ignored) {}
                            });
                        }

                        LOGGER.info("Updated MelonTitles to {}! Restart server to apply.", latestTag);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not check GitHub for MelonTitles updates: {}", e.getMessage());
        }
    }


    public static void syncAllPlayersFromDiscord() {
        if (DiscordIntegration.INSTANCE == null || DiscordIntegration.INSTANCE.getJDA() == null) {
            LOGGER.warn("Discord Integration JDA not ready; keeping existing disk cache.");
            return;
        }

        JDA jda = DiscordIntegration.INSTANCE.getJDA();
        Guild guild = jda.getGuildById(rulesConfig.guildId);
        if (guild == null) {
            LOGGER.warn("Could not find Discord Guild ID: {}. Check melon-titles-rules.json!", rulesConfig.guildId);
            return;
        }

        Map<String, CachedPlayerTitle> newDiskCache = new LinkedHashMap<>();

        for (PlayerLink link : LinkManager.getAllLinks()) {
            if (link.mcPlayerUUID == null || link.discordID == null) continue;

            try {
                UUID mcUuid = UUID.fromString(link.mcPlayerUUID);
                Member member = guild.retrieveMemberById(link.discordID).complete();
                if (member == null) continue;

                RoleRule bestRule = null;
                for (Role role : member.getRoles()) {
                    RoleRule rule = rulesConfig.roles.get(role.getId());
                    if (rule != null && (bestRule == null || rule.priority > bestRule.priority)) {
                        bestRule = rule;
                    }
                }

                if (bestRule != null) {
                    CachedPlayerTitle entry = new CachedPlayerTitle(link.discordID, bestRule.prefix, bestRule.color);
                    newDiskCache.put(mcUuid.toString(), entry);
                }
            } catch (Exception e) {
LOGGER.debug("Could not fetch member for Discord ID {}", link.discordID);
}
}
saveCacheToDisk(newDiskCache);
rebuildRamCache(newDiskCache);
LOGGER.info("Synced {} player titles from Discord.", newDiskCache.size());
}
private static void loadRules() {
try {
if (!Files.exists(RULES_FILE)) {
rulesConfig = new RulesConfig();
rulesConfig.guildId = "1300900710250184766";
rulesConfig.roles.put("123456789012345678", new RoleRule("[Staff] ", "#FF5555", 100));
rulesConfig.roles.put("987654321098765432", new RoleRule("[ATM9 Completionist] ", "#FFAA00", 50));
try (Writer writer = Files.newBufferedWriter(RULES_FILE)) {
GSON.toJson(rulesConfig, writer);
}
return;
}
try (Reader reader = Files.newBufferedReader(RULES_FILE)) {
rulesConfig = GSON.fromJson(reader, RulesConfig.class);
}
} catch (Exception e) {
LOGGER.error("Error loading melon-titles-rules.json", e);
}
}
private static void loadCacheFromDisk() {
if (!Files.exists(CACHE_FILE)) return;
try (Reader reader = Files.newBufferedReader(CACHE_FILE)) {
Type type = new TypeToken<Map<String, CachedPlayerTitle>>() {}.getType();
Map<String, CachedPlayerTitle> loaded = GSON.fromJson(reader, type);
if (loaded != null) {
rebuildRamCache(loaded);
LOGGER.info("Loaded {} cached player titles from disk.", loaded.size());
}
} catch (Exception e) {
LOGGER.error("Error loading melon-titles-cache.json", e);
}
}
private static void saveCacheToDisk(Map<String, CachedPlayerTitle> cacheData) {
try (Writer writer = Files.newBufferedWriter(CACHE_FILE)) {
GSON.toJson(cacheData, writer);
} catch (Exception e) {
LOGGER.error("Error saving melon-titles-cache.json", e);
}
}
private static void rebuildRamCache(Map<String, CachedPlayerTitle> cacheData) {
ACTIVE_PREFIXES.clear();
for (Map.Entry<String, CachedPlayerTitle> entry : cacheData.entrySet()) {
try {
UUID uuid = UUID.fromString(entry.getKey());
CachedPlayerTitle data = entry.getValue();
TextColor color = TextColor.parseColor(data.color);
Component comp = Component.literal(data.prefix)
.withStyle(Style.EMPTY.withColor(color != null ? color : TextColor.fromRgb(0xFFFFFF)));
ACTIVE_PREFIXES.put(uuid, comp);
} catch (Exception ignored) {}
}
if (ServerLifecycleHooks.getCurrentServer() != null) {
ServerLifecycleHooks.getCurrentServer().execute(() -> {
for (ServerPlayer player : ServerLifecycleHooks.getCurrentServer().getPlayerList().getPlayers()) {
player.refreshDisplayName();
}
});
}
}

public static class RulesConfig {
public String guildId = "";
public Map<String, RoleRule> roles = new LinkedHashMap<>();
}
public static class RoleRule {
public String prefix;
public String color;
public int priority;
public RoleRule(String prefix, String color, int priority) {
this.prefix = prefix;
this.color = color;
this.priority = priority;
}
}
public static class CachedPlayerTitle {
public String discordId;
public String prefix;
public String color;
public CachedPlayerTitle(String discordId, String prefix, String color) {
this.discordId = discordId;
this.prefix = prefix;
this.color = color;
}
}
}