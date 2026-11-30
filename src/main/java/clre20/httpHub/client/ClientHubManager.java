package clre20.httpHub.client;

import clre20.httpHub.HttpHub;
import clre20.httpHub.api.HttpHubClientService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 集中管理所有外部插件的外聯請求與更新檢查。
 * 使用單例 HttpClient + Java 25 原生虛擬執行緒，不浪費任何 OS 線程。
 */
public final class ClientHubManager implements HttpHubClientService, Listener {

    private static class PluginRecord {
        final String pluginName;
        final String repo;
        final String currentVersion;
        final String permission;
        final Consumer<UpdateInfo> callback;
        final AtomicInteger requests = new AtomicInteger();
        volatile String latestVersion = "";
        volatile boolean hasUpdate = false;
        volatile String reason = "";
        volatile long lastActive = System.currentTimeMillis();
        volatile long checkedAt;
        volatile boolean checkOnStartup = true;
        volatile boolean notifyOnJoin = true;
        java.io.File configFile;

        PluginRecord(String pluginName, String repo, String currentVersion, String permission, Consumer<UpdateInfo> callback) {
            this.pluginName = pluginName;
            this.repo = repo;
            this.currentVersion = currentVersion;
            this.permission = permission;
            this.callback = callback;
        }
    }

    private final HttpHub plugin;
    private final HttpClient client;
    private final Map<String, PluginRecord> registeredPlugins = new ConcurrentHashMap<>();

    public ClientHubManager(HttpHub plugin) {
        this.plugin = plugin;
        this.client = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    private PluginRecord getOrAdd(Plugin caller) {
        String name = caller != null ? caller.getName() : "Unknown";
        return registeredPlugins.computeIfAbsent(name, k -> new PluginRecord(k, "", "", "", null));
    }

    @Override
    public CompletableFuture<String> getStringAsync(Plugin caller, String url) {
        PluginRecord rec = getOrAdd(caller);
        rec.requests.incrementAndGet();
        rec.lastActive = System.currentTimeMillis();
        plugin.getLogger().info(plugin.messages().console("audit-request", "plugin", rec.pluginName, "method", "GET", "url", url));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", "Minecraft-HttpHub-SharedClient")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        return client.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(HttpResponse::body);
    }

    @Override
    public CompletableFuture<HttpResponse<byte[]>> sendAsync(Plugin caller, HttpRequest request) {
        PluginRecord rec = getOrAdd(caller);
        rec.requests.incrementAndGet();
        rec.lastActive = System.currentTimeMillis();
        plugin.getLogger().info(plugin.messages().console("audit-request", "plugin", rec.pluginName, "method", request.method(),
                "url", request.uri()));

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    /** 檢查結果快取 10 分鐘；沒有定時輪詢，只在登記時與管理員登入（快取過期）時查詢。 */
    private static final long CACHE_MILLIS = 10 * 60 * 1000L;

    /**
     * 登記集中更新檢查。會讀插件 config.yml 的 update-checker 開關（check-on-startup／notify-on-join，
     * 舊寫法 enabled／notify-op 也認得），關掉的就不檢查或不提醒。
     */
    @Override
    public void registerUpdateCheck(Plugin caller, String repo, String currentVersion, String permission, Consumer<UpdateInfo> callback) {
        String name = caller != null ? caller.getName() : "Unknown";
        PluginRecord rec = new PluginRecord(name, repo, currentVersion, permission, callback);
        rec.configFile = caller == null ? null : new java.io.File(caller.getDataFolder(), "config.yml");
        rec.latestVersion = plugin.messages().get("status.client-checking");
        registeredPlugins.put(name, rec);
        plugin.getLogger().info(plugin.messages().console("audit-update-register", "plugin", name, "repo", repo,
                "version", currentVersion));
        // 讀設定與查詢都在虛擬執行緒，不佔主執行緒
        Thread.ofVirtual().name("HttpHub-update-register").start(() -> {
            readToggles(rec);
            if (rec.checkOnStartup) {
                checkPluginUpdate(rec, null);
            } else {
                rec.latestVersion = plugin.messages().get("status.client-disabled");
            }
        });
    }

    /** 讀插件 config.yml 的 update-checker 開關（找不到時預設開啟）。 */
    private static void readToggles(PluginRecord rec) {
        if (rec.configFile == null || !rec.configFile.isFile()) {
            return;
        }
        org.bukkit.configuration.file.YamlConfiguration y =
                org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(rec.configFile);
        Boolean startup = null;
        Boolean join = null;
        for (String key : y.getKeys(true)) {
            if (!(y.get(key) instanceof Boolean b)) {
                continue;
            }
            if (startup == null && (key.endsWith("update-checker.check-on-startup") || key.endsWith("update-checker.enabled"))) {
                startup = b;
            } else if (join == null && (key.endsWith("update-checker.notify-on-join") || key.endsWith("update-checker.notify-op"))) {
                join = b;
            }
        }
        // update-checker.enabled 是「整個關掉」：連登入提醒也不做
        boolean disabledAll = Boolean.FALSE.equals(y.get(findKey(y, "update-checker.enabled")));
        rec.checkOnStartup = startup == null || startup;
        rec.notifyOnJoin = !disabledAll && (join == null || join);
    }

    private static String findKey(org.bukkit.configuration.file.YamlConfiguration y, String suffix) {
        for (String key : y.getKeys(true)) {
            if (key.endsWith(suffix)) {
                return key;
            }
        }
        return "\u0000";
    }

    /**
     * 查詢最新版本（讀 github.com 的轉址，不受 API 每小時 60 次限制）。快取未過期時直接用快取。
     *
     * @param then 完成後在虛擬執行緒呼叫（可為 null）
     */
    private void checkPluginUpdate(PluginRecord rec, Runnable then) {
        if (rec.repo == null || rec.repo.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - rec.checkedAt < CACHE_MILLIS) {
            if (then != null) {
                then.run();
            }
            return;
        }
        rec.checkedAt = now;
        rec.requests.incrementAndGet();
        clre20.httpHub.update.UpdateLookup.latest(rec.repo, "HttpHub-Central-UpdateChecker").whenComplete((tag, err) -> {
            rec.lastActive = System.currentTimeMillis();
            if (err != null) {
                rec.latestVersion = plugin.messages().get("status.client-failed");
                rec.reason = String.valueOf(err.getCause() != null ? err.getCause().getMessage() : err.getMessage());
                rec.hasUpdate = false;
                rec.checkedAt = 0; // 失敗不快取，下次再試
            } else if (tag == null) {
                rec.latestVersion = plugin.messages().get("status.client-no-release");
                rec.reason = "";
                rec.hasUpdate = false;
            } else {
                rec.latestVersion = tag;
                int cmp = clre20.httpHub.update.UpdateLookup.compare(tag, rec.currentVersion);
                rec.hasUpdate = cmp > 0;
                rec.reason = plugin.messages().get(rec.hasUpdate ? "status.reason-newer" : cmp < 0 ? "status.reason-dev" : "status.reason-latest",
                        "latest", tag);
            }
            if (rec.callback != null) {
                try {
                    rec.callback.accept(new UpdateInfo(rec.pluginName, rec.currentVersion, rec.latestVersion, rec.hasUpdate, rec.reason));
                } catch (Throwable ignored) {
                }
            }
            if (then != null) {
                then.run();
            }
        });
    }

    /** 這位玩家要收到哪些插件的提醒（OP 或有該插件的權限，且插件沒關掉登入提醒）。 */
    private static boolean wants(Player p, PluginRecord r) {
        return r.notifyOnJoin && (p.isOp() || (r.permission != null && !r.permission.isEmpty() && p.hasPermission(r.permission)));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        boolean any = false;
        for (PluginRecord r : registeredPlugins.values()) {
            if (wants(p, r)) {
                any = true;
                break;
            }
        }
        if (!any) {
            return;
        }
        java.util.UUID id = p.getUniqueId();
        // 登入 3 秒後提醒；快取過期的插件先重新查詢（每個插件 10 分鐘最多查一次）
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player pl = Bukkit.getPlayer(id);
            if (pl == null) return;
            for (PluginRecord r : registeredPlugins.values()) {
                if (!wants(pl, r)) continue;
                checkPluginUpdate(r, () -> {
                    if (!r.hasUpdate || !plugin.isEnabled()) return;
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        Player again = Bukkit.getPlayer(id);
                        if (again != null) {
                            plugin.messages().send(again, "version.plugin-update", "plugin", r.pluginName,
                                    "latest", r.latestVersion, "current", r.currentVersion,
                                    "url", "https://github.com/" + r.repo + "/releases");
                        }
                    });
                });
            }
        }, 60L);
    }

    @Override
    public List<PluginClientInfo> getConnectedPlugins() {
        List<PluginClientInfo> list = new ArrayList<>();
        for (PluginRecord r : registeredPlugins.values()) {
            list.add(new PluginClientInfo(r.pluginName, r.repo, r.currentVersion, r.latestVersion,
                    r.hasUpdate, r.requests.get(), r.lastActive));
        }
        return list;
    }
}
