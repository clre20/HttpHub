# HttpHub

HttpHub 是 Paper 伺服器的共用 HTTP 伺服器與集中外聯 HTTP 網關插件。

許多插件需要提供 HTTP 服務（例如發送資源包、網頁面板、接收 Webhook），或對外發送 HTTP 請求（例如檢查 GitHub 更新、呼叫第三方 API）。各插件各開一個端口，會讓防火牆設定變亂、容易撞端口；各自維護 `HttpClient` 與執行緒池，則會讓執行緒數量失控。

裝了 HttpHub 之後：
1. **共用一個端口**：所有支援的插件都掛在同一個 HTTP 端口，各自放在專屬路徑（`/<插件名稱>/...`）。
2. **集中外聯**：插件透過 `HttpHubAPI` 發送非同步 HTTP 請求、登記更新檢查，全服共用一個以虛擬執行緒執行的 `HttpClient`。

## 功能特性

* **一個端口給所有插件**：
  * 每個插件的內容放在 `/<插件名稱>/` 底下（例如 `/customdisc/pack.zip`），路徑互不干擾。
  * 插件停用時，它註冊的路徑會自動移除。
  * `/httphub reload` 可在執行中更換端口。
* **集中外聯 HTTP 請求**：
  * 提供 `HttpHubAPI.getStringAsync()` 與 `HttpHubAPI.sendAsync()`。
  * 全伺服器共用一個 `HttpClient`，以虛擬執行緒執行，各插件不用自建執行緒池。
* **集中版本檢查**：
  * 提供 `HttpHubAPI.registerUpdateCheck()`，插件不用自己維護連線與背景執行緒。
  * 由 HttpHub 統一向 GitHub Releases 查詢，並在有權限的管理員登入 3 秒後提醒；會照各插件 `config.yml` 的 `update-checker` 開關。
  * 讀 GitHub 的轉址取得最新版本，不受每小時 60 次的 API 限制。
* **稽核日誌**：
  * 插件透過 HttpHub 發出的請求與更新登記，都會在後台留下 `[Audit]` 紀錄，清楚記錄來源與目標。
* **`/httphub status` 狀態面板**：
  * 列出伺服器狀態、各插件掛載的路徑、已連接的插件、請求數與版本檢查結果（本機比 GitHub 新時標示「開發版」）。
* **自動判斷下載網址**：
  * `public-url` 預設 `auto`：玩家用什麼 IP 或網域連進伺服器，下載網址就用那個位址。
  * 支援放在 Nginx、Cloudflare 等反向代理後面。
* **內建防護**：
  * 單一 IP 連線數與每秒請求數限制、讀取標頭逾時、卡住的傳輸自動切斷、固定的處理執行緒數，避免惡意連線拖垮伺服器。
* **設定與訊息**：
  * 所有文字都在 `messages.yml`；`config.yml`、`messages.yml` 啟動與重載時自動補上缺少的項目。

## 支援環境

* **伺服器**：Paper 1.21.x、26.x（Java 21 以上）
* **相容核心**：Purpur 等 Paper 分支

## 指令與權限

主指令為 `/httphub`，別名 `/hhub`。

| 指令 | 說明 | 執行端 | 權限節點 | 預設 |
| :--- | :--- | :--- | :--- | :--- |
| `/httphub`、`/httphub help` | 顯示指令說明 | 遊戲內／控制台 | `httphub.help` | 所有人 |
| `/httphub status` | 伺服器狀態、掛載路徑、已連接插件與更新檢查結果 | 遊戲內／控制台 | `httphub.status` | OP |
| `/httphub version` | 查看版本並檢查更新 | 遊戲內／控制台 | `httphub.version` | OP |
| `/httphub reload` | 重新載入設定檔 | 遊戲內／控制台 | `httphub.reload` | OP |

> - `httphub.*`（預設 OP）包含以上全部權限
> - 有 `httphub.version` 的管理員登入 3 秒後，若有新版本會收到提醒

## 設定檔

`config.yml` 主要項目：

| 項目 | 說明 |
| :--- | :--- |
| `server.host`、`server.port` | 綁定的位址與 TCP 端口（預設 `52010`，記得在防火牆開放） |
| `server.public-url` | 玩家下載用的網址根目錄；`auto` 使用玩家連線的位址 |
| `server.threads`、`server.queue` | 處理執行緒數量、等待處理的連線上限 |
| `limits.max-connections-per-ip` | 同一 IP 同時最多幾個連線 |
| `limits.requests-per-second` | 同一 IP 每秒最多幾個請求 |
| `limits.stall-seconds` | 連續幾秒沒有進度就切斷 |
| `limits.header-timeout-seconds` | 讀取請求標頭的時限 |
| `limits.max-body-kb` | POST 內容上限 |
| `limits.trusted-proxies` | 反向代理的 IP（不受連線數限制，改用 X-Forwarded-For 當作玩家 IP） |
| `update-checker.check-on-startup`、`update-checker.notify-on-join` | 版本檢查 |

## 開發者 API：讓你的插件使用 HttpHub

### 1. Maven 依賴

```xml
<dependency>
    <groupId>clre20</groupId>
    <artifactId>HttpHub</artifactId>
    <version>1.1.1</version>
    <scope>provided</scope>
</dependency>
```

### 2. plugin.yml

```yaml
softdepend: [ HttpHub ]
```

> 沒裝 HttpHub 時不能碰到它的類別：先用 `getServer().getPluginManager().isPluginEnabled("HttpHub")` 確認，再呼叫 HttpHub 的 API（建議把用到 HttpHub 的程式放在獨立的類別）。

### 3. 程式範例

#### A. 集中版本檢查（建議所有插件使用）
不用自己開連線與背景執行緒，由 HttpHub 查詢並在管理員登入 3 秒後提醒：

```java
import clre20.httpHub.api.HttpHubAPI;

public class MyPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        if (getServer().getPluginManager().isPluginEnabled("HttpHub") && HttpHubAPI.isAvailable()) {
            HttpHubAPI.registerUpdateCheck(this, "clre20/MyPlugin", getPluginMeta().getVersion(), "myplugin.version", info -> {
                if (info.hasUpdate()) {
                    getLogger().warning("New version: " + info.latestVersion() + " (current " + info.currentVersion() + ")");
                }
            });
        }
    }
}
```

#### B. 非同步發送 HTTP GET 請求
使用伺服器共用的 HttpClient：

```java
HttpHubAPI.getStringAsync(this, "https://api.github.com/zen")
    .thenAccept(body -> getLogger().info("GitHub: " + body))
    .exceptionally(err -> {
        getLogger().warning("Request failed: " + err.getMessage());
        return null;
    });
```

#### C. 提供檔案下載或網頁端點

```java
import clre20.httpHub.api.HttpHubService;
import clre20.httpHub.api.Response;
import clre20.httpHub.api.Route;

HttpHubService hub = HttpHubService.get();        // 沒裝 HttpHub 時是 null
if (hub != null) {
    // /myplugin/pack.zip：從記憶體送出檔案
    Route pack = hub.serve(this, "pack.zip", zipBytes, "application/zip");
    String url = hub.url(player, pack);           // 給玩家的下載網址
    // /myplugin/api/...：動態回應（在 HttpHub 的執行緒上執行，不是主執行緒）
    hub.handlePrefix(this, "api", request -> Response.json(200, "{\"ok\":true}"));
}
```

---

# HttpHub

HttpHub is a shared HTTP server and central outbound HTTP gateway for Paper servers.

Many plugins need to serve HTTP (resource packs, web panels, webhooks) or send HTTP requests (GitHub update checks, third-party APIs). Each plugin opening its own port makes firewall setup messy and causes port clashes; each plugin keeping its own `HttpClient` and thread pool makes the thread count grow out of control.

With HttpHub:
1. **One shared port**: every supported plugin is served on the same HTTP port, each under its own path (`/<plugin-name>/...`).
2. **Central outbound requests**: plugins send asynchronous HTTP requests and register update checks through `HttpHubAPI`, sharing one `HttpClient` that runs on virtual threads.

## Features

* **One port for every plugin**:
  * Each plugin's content lives under `/<plugin-name>/` (e.g. `/customdisc/pack.zip`), so paths never collide.
  * When a plugin is disabled, its paths are removed automatically.
  * `/httphub reload` can change the port while the server runs.
* **Central outbound HTTP requests**:
  * Provides `HttpHubAPI.getStringAsync()` and `HttpHubAPI.sendAsync()`.
  * The whole server shares one `HttpClient` running on virtual threads, so plugins don't need their own thread pools.
* **Central update checks**:
  * Provides `HttpHubAPI.registerUpdateCheck()`, so plugins don't keep their own connections and background threads.
  * HttpHub checks GitHub Releases and reminds admins with the permission 3 seconds after they join; it respects each plugin's `update-checker` settings in its `config.yml`.
  * Reads GitHub's redirect to get the latest version, so the 60-requests-per-hour API limit doesn't apply.
* **Audit log**:
  * Requests and update registrations made through HttpHub leave an `[Audit]` line in the console with the source and target.
* **`/httphub status` dashboard**:
  * Server status, paths registered by each plugin, connected plugins, request counts and update check results (labelled "dev build" when the local version is newer than GitHub).
* **Automatic download URL**:
  * `public-url` defaults to `auto`: the download URL uses whatever IP or domain the player connected with.
  * Works behind reverse proxies such as Nginx and Cloudflare.
* **Built-in protection**:
  * Per-IP connection and request-rate limits, header read timeout, automatic cut-off for stalled transfers and a fixed worker thread count, so malicious connections can't bring the server down.
* **Config & messages**:
  * All text is in `messages.yml`; missing keys in `config.yml` and `messages.yml` are added on start and reload.

## Requirements

* **Server**: Paper 1.21.x, 26.x (Java 21+)
* **Compatible forks**: Purpur and other Paper forks

## Commands & Permissions

Main command: `/httphub`, alias `/hhub`.

| Command | Description | Executor | Permission Node | Default |
| :--- | :--- | :--- | :--- | :--- |
| `/httphub`, `/httphub help` | Show command help | Player / Console | `httphub.help` | Everyone |
| `/httphub status` | Server status, paths, connected plugins and update results | Player / Console | `httphub.status` | OP |
| `/httphub version` | Show the version and check for updates | Player / Console | `httphub.version` | OP |
| `/httphub reload` | Reload the config | Player / Console | `httphub.reload` | OP |

> - `httphub.*` (OP by default) grants all of the above
> - Admins with `httphub.version` get a notice 3 seconds after joining when a new version is out

## Configuration

Main `config.yml` options:

| Option | Description |
| :--- | :--- |
| `server.host`, `server.port` | Bind address and TCP port (default `52010`; open it in your firewall) |
| `server.public-url` | Base URL for player downloads; `auto` uses the address the player connected with |
| `server.threads`, `server.queue` | Worker threads, max connections waiting to be handled |
| `limits.max-connections-per-ip` | Max simultaneous connections per IP |
| `limits.requests-per-second` | Max requests per second per IP |
| `limits.stall-seconds` | Cut a connection after this many seconds without progress |
| `limits.header-timeout-seconds` | Time limit for reading request headers |
| `limits.max-body-kb` | Max POST body size |
| `limits.trusted-proxies` | Reverse proxy IPs (no connection limit; X-Forwarded-For is used as the player IP) |
| `update-checker.check-on-startup`, `update-checker.notify-on-join` | Update checks |

## Developer API: Using HttpHub in Your Plugin

### 1. Maven dependency

```xml
<dependency>
    <groupId>clre20</groupId>
    <artifactId>HttpHub</artifactId>
    <version>1.1.1</version>
    <scope>provided</scope>
</dependency>
```

### 2. plugin.yml

```yaml
softdepend: [ HttpHub ]
```

> Don't touch HttpHub's classes when it isn't installed: check `getServer().getPluginManager().isPluginEnabled("HttpHub")` first, then call its API (keeping HttpHub code in a separate class is recommended).

### 3. Code examples

#### A. Central update check (recommended for every plugin)
No connections or background threads of your own; HttpHub checks and reminds admins 3 seconds after they join:

```java
import clre20.httpHub.api.HttpHubAPI;

public class MyPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        if (getServer().getPluginManager().isPluginEnabled("HttpHub") && HttpHubAPI.isAvailable()) {
            HttpHubAPI.registerUpdateCheck(this, "clre20/MyPlugin", getPluginMeta().getVersion(), "myplugin.version", info -> {
                if (info.hasUpdate()) {
                    getLogger().warning("New version: " + info.latestVersion() + " (current " + info.currentVersion() + ")");
                }
            });
        }
    }
}
```

#### B. Asynchronous HTTP GET
Using the server's shared HttpClient:

```java
HttpHubAPI.getStringAsync(this, "https://api.github.com/zen")
    .thenAccept(body -> getLogger().info("GitHub: " + body))
    .exceptionally(err -> {
        getLogger().warning("Request failed: " + err.getMessage());
        return null;
    });
```

#### C. Serve a file download or web endpoint

```java
import clre20.httpHub.api.HttpHubService;
import clre20.httpHub.api.Response;
import clre20.httpHub.api.Route;

HttpHubService hub = HttpHubService.get();        // null when HttpHub isn't installed
if (hub != null) {
    // /myplugin/pack.zip: serve a file from memory
    Route pack = hub.serve(this, "pack.zip", zipBytes, "application/zip");
    String url = hub.url(player, pack);           // download URL for a player
    // /myplugin/api/...: dynamic responses (run on HttpHub's threads, not the main thread)
    hub.handlePrefix(this, "api", request -> Response.json(200, "{\"ok\":true}"));
}
```
