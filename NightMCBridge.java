package fun.nightmc.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * NightMCBridge — Connects NightMC website & INR store to Paper / Purpur 1.21.11.
 * Features:
 *   - Instant store delivery polling every 5s (plus on player join and /nightmc claim)
 *   - Single-use 6-digit login verification code via /nightmc link
 *   - Live online player count, player names, and Kills/Deaths/Playtime sync
 *   - Strict IGN & command-prefix allowlist to prevent command injection
 *
 * Owner: NotXenro
 */
public final class NightMCBridge extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    private static final Pattern SAFE_IGN_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{3,16}$");
    private static final Pattern UNSAFE_CHARS_PATTERN = Pattern.compile("[\\r\\n;|&`]");

    private HttpClient httpClient;
    private String apiUrl;
    private String pluginToken;
    private String gamemode;
    private List<String> allowedPrefixes;
    private List<String> onlineOnlyPrefixes;

    private final Set<String> inFlightOrderIds = ConcurrentHashMap.newKeySet();
    private volatile String lastSyncStatus = "Waiting for first sync...";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .build();

        if (getCommand("nightmc") != null) {
            getCommand("nightmc").setExecutor(this);
            getCommand("nightmc").setTabCompleter(this);
        }
        getServer().getPluginManager().registerEvents(this, this);

        long pollTicks = Math.max(3, getConfig().getInt("poll-interval-seconds", 5)) * 20L;
        long statsTicks = Math.max(5, getConfig().getInt("stats-sync-seconds", 15)) * 20L;

        // Instant delivery poll loop
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pollPendingOrders, 40L, pollTicks);
        // Live players & K/D stats sync loop
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pushLiveStats, 60L, statsTicks);

        getLogger().info("NightMCBridge 1.0.0 enabled for gamemode [" + gamemode + "] (Paper 1.21.11).");
        if (!isConfigured()) {
            getLogger().warning("Please set 'api-url' and 'plugin-token' in plugins/NightMCBridge/config.yml!");
        }
    }

    @Override
    public void onDisable() {
        getLogger().info("NightMCBridge disabled.");
    }

    private void loadSettings() {
        reloadConfig();
        this.apiUrl = getConfig().getString("api-url", "").trim().replaceAll("/+$", "");
        this.pluginToken = getConfig().getString("plugin-token", "").trim();
        this.gamemode = getConfig().getString("gamemode", "lifesteal").trim().toLowerCase(Locale.ROOT);
        this.allowedPrefixes = getConfig().getStringList("allowed-command-prefixes");
        if (this.allowedPrefixes.isEmpty()) {
            this.allowedPrefixes = Arrays.asList("lp ", "crates ", "points ", "eco ", "give ");
        }
        this.onlineOnlyPrefixes = getConfig().getStringList("online-only-prefixes");
    }

    private boolean isConfigured() {
        return !apiUrl.isEmpty()
                && !apiUrl.contains("YOUR_NIGHTMC_SITE_URL")
                && !pluginToken.isEmpty()
                && !pluginToken.contains("PASTE_YOUR_SECRET_TOKEN_HERE");
    }

    // ============================= EVENTS =============================

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        // Trigger fast delivery & stats sync when a player joins
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
            pollPendingOrders();
            pushLiveStats();
        }, 40L);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, this::pushLiveStats, 20L);
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, this::pushLiveStats, 20L);
    }

    // ============================= COMMANDS =============================

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);

        switch (sub) {
            case "link" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(Component.text("Only in-game players can run /nightmc link.", NamedTextColor.RED));
                    return true;
                }
                if (!isConfigured()) {
                    player.sendMessage(Component.text("[NightMC] Bridge is not configured yet. Ask staff.", NamedTextColor.RED));
                    return true;
                }
                player.sendMessage(Component.text("[NightMC] Generating your secure login code...", NamedTextColor.GRAY));
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> requestLinkCode(player));
                return true;
            }
            case "claim" -> {
                if (!isConfigured()) {
                    sender.sendMessage(Component.text("[NightMC] Store bridge is not configured yet.", NamedTextColor.RED));
                    return true;
                }
                sender.sendMessage(Component.text("[NightMC] Checking store queue for instant delivery...", NamedTextColor.GREEN));
                Bukkit.getScheduler().runTaskAsynchronously(this, this::pollPendingOrders);
                return true;
            }
            case "status" -> {
                sender.sendMessage(Component.text("=== NightMCBridge (1.21.11) ===", NamedTextColor.GREEN));
                sender.sendMessage(Component.text("Gamemode: " + gamemode, NamedTextColor.AQUA));
                sender.sendMessage(Component.text("Configured: " + (isConfigured() ? "Yes" : "No"), NamedTextColor.WHITE));
                sender.sendMessage(Component.text("Last Sync: " + lastSyncStatus, NamedTextColor.GRAY));
                return true;
            }
            case "reload" -> {
                if (!sender.hasPermission("nightmc.admin")) {
                    sender.sendMessage(Component.text("You don't have permission to reload NightMCBridge.", NamedTextColor.RED));
                    return true;
                }
                loadSettings();
                sender.sendMessage(Component.text("[NightMC] Configuration reloaded.", NamedTextColor.GREEN));
                return true;
            }
            default -> {
                sender.sendMessage(Component.text("NightMC Commands:", NamedTextColor.GREEN));
                sender.sendMessage(Component.text(" /nightmc link — Get a 6-digit website login code", NamedTextColor.WHITE));
                sender.sendMessage(Component.text(" /nightmc claim — Trigger instant store delivery", NamedTextColor.WHITE));
                sender.sendMessage(Component.text(" /nightmc status — View website sync status", NamedTextColor.WHITE));
                if (sender.hasPermission("nightmc.admin")) {
                    sender.sendMessage(Component.text(" /nightmc reload — Reload config.yml", NamedTextColor.YELLOW));
                }
                return true;
            }
        }
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(Arrays.asList("link", "claim", "status"));
            if (sender.hasPermission("nightmc.admin")) {
                opts.add("reload");
            }
            return opts.stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT)))
                    .toList();
        }
        return Collections.emptyList();
    }

    // ============================= API SYNC LOGIC =============================

    private void requestLinkCode(Player player) {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("ign", player.getName());
            body.addProperty("uuid", player.getUniqueId().toString());
            body.addProperty("gamemode", gamemode);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl + "/api/plugin/link-code"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + pluginToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
                String code = json.get("code").getAsString();
                Bukkit.getScheduler().runTask(this, () -> {
                    player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.4f);
                    player.sendMessage(Component.text("================================", NamedTextColor.DARK_AQUA));
                    player.sendMessage(Component.text("NightMC Website Login Code: ", NamedTextColor.WHITE)
                            .append(Component.text(code, NamedTextColor.GREEN)));
                    player.sendMessage(Component.text("Enter this code on the website Login modal (expires in 10 min).", NamedTextColor.GRAY));
                    player.sendMessage(Component.text("================================", NamedTextColor.DARK_AQUA));
                });
            } else {
                Bukkit.getScheduler().runTask(this, () ->
                        player.sendMessage(Component.text("[NightMC] Could not get code (HTTP " + res.statusCode() + ").", NamedTextColor.RED)));
            }
        } catch (Exception ex) {
            getLogger().warning("Link code request failed: " + ex.getMessage());
            Bukkit.getScheduler().runTask(this, () ->
                    player.sendMessage(Component.text("[NightMC] Website is temporarily unreachable.", NamedTextColor.RED)));
        }
    }

    private void pollPendingOrders() {
        if (!isConfigured()) return;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl + "/api/plugin/pending?gamemode=" + gamemode))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + pluginToken)
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                lastSyncStatus = "HTTP " + res.statusCode() + " from store API";
                return;
            }

            JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
            JsonArray arr = json.has("orders") ? json.getAsJsonArray("orders") : new JsonArray();
            lastSyncStatus = "OK (" + arr.size() + " pending)";

            for (JsonElement elem : arr) {
                JsonObject order = elem.getAsJsonObject();
                String id = order.get("id").getAsString();
                String ign = order.get("ign").getAsString();
                String productName = order.has("productName") ? order.get("productName").getAsString() : "Store Item";
                String cmd = order.get("command").getAsString();

                if (!inFlightOrderIds.add(id)) continue;

                // Validate IGN & command safety BEFORE touching Bukkit main thread
                if (!isSafeOrder(ign, cmd)) {
                    getLogger().warning("Blocked unsafe command for order " + id + ": " + cmd);
                    inFlightOrderIds.remove(id);
                    continue;
                }

                // Dispatch strictly on the main server thread
                Bukkit.getScheduler().runTask(this, () -> {
                    try {
                        Player onlinePlayer = Bukkit.getPlayerExact(ign);
                        if (requiresOnlinePlayer(cmd) && onlinePlayer == null) {
                            inFlightOrderIds.remove(id);
                            return; // Wait until player joins so crate keys aren't lost
                        }

                        boolean ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.trim());
                        if (ok) {
                            getLogger().info("Delivered order " + id + " (" + productName + ") to " + ign);
                            if (onlinePlayer != null) {
                                onlinePlayer.playSound(onlinePlayer.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
                                onlinePlayer.sendMessage(Component.text("[NightMC Store] ", NamedTextColor.GREEN)
                                        .append(Component.text("Delivered " + productName + "!", NamedTextColor.WHITE)));
                            }
                            Bukkit.getScheduler().runTaskAsynchronously(this, () -> acknowledgeOrder(id, true));
                        } else {
                            getLogger().warning("Command returned false for order " + id + ": " + cmd);
                            inFlightOrderIds.remove(id);
                        }
                    } catch (Exception ex) {
                        getLogger().warning("Error executing order " + id + ": " + ex.getMessage());
                        inFlightOrderIds.remove(id);
                    }
                });
            }
        } catch (Exception ex) {
            lastSyncStatus = "Offline (" + ex.getClass().getSimpleName() + ")";
        }
    }

    private void acknowledgeOrder(String orderId, boolean success) {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("orderId", orderId);
            body.addProperty("success", success);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl + "/api/plugin/ack"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + pluginToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                    .build();

            httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            getLogger().warning("Failed to acknowledge order " + orderId + ": " + ex.getMessage());
        } finally {
            inFlightOrderIds.remove(orderId);
        }
    }

    private void pushLiveStats() {
        if (!isConfigured()) return;
        // Snapshot online players & stats safely on the main thread
        Bukkit.getScheduler().runTask(this, () -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("gamemode", gamemode);
            payload.addProperty("online", Bukkit.getOnlinePlayers().size());
            payload.addProperty("max", Bukkit.getMaxPlayers());
            payload.addProperty("version", Bukkit.getMinecraftVersion());

            JsonArray playersArr = new JsonArray();
            for (Player p : Bukkit.getOnlinePlayers()) {
                JsonObject obj = new JsonObject();
                obj.addProperty("ign", p.getName());
                obj.addProperty("kills", p.getStatistic(Statistic.PLAYER_KILLS));
                obj.addProperty("deaths", p.getStatistic(Statistic.DEATHS));
                int playTicks = p.getStatistic(Statistic.PLAY_ONE_MINUTE);
                obj.addProperty("playtimeHours", Math.round((playTicks / 20.0 / 3600.0) * 10.0) / 10.0);
                obj.addProperty("streak", 0);
                playersArr.add(obj);
            }
            payload.add("players", playersArr);

            Bukkit.getScheduler().runTaskAsynchronously(this, () -> sendStatsPayload(payload.toString()));
        });
    }

    private void sendStatsPayload(String jsonBody) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl + "/api/plugin/stats"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + pluginToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                lastSyncStatus = "Connected & synced";
            }
        } catch (Exception ex) {
            lastSyncStatus = "Stats sync failed (" + ex.getClass().getSimpleName() + ")";
        }
    }

    private boolean isSafeOrder(String ign, String rawCommand) {
        if (ign == null || !SAFE_IGN_PATTERN.matcher(ign.trim()).matches()) return false;
        if (rawCommand == null) return false;
        String cmd = rawCommand.trim();
        if (cmd.length() < 4 || cmd.length() > 220) return false;
        if (UNSAFE_CHARS_PATTERN.matcher(cmd).find()) return false;
        String lower = cmd.toLowerCase(Locale.ROOT);
        for (String prefix : allowedPrefixes) {
            if (lower.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean requiresOnlinePlayer(String rawCommand) {
        String lower = rawCommand.trim().toLowerCase(Locale.ROOT);
        for (String prefix : onlineOnlyPrefixes) {
            if (lower.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
