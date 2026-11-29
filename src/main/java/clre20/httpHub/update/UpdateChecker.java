package clre20.httpHub.update;


import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 從 GitHub Releases 檢查新版本。
 * 結果快取 10 分鐘、不定時輪詢；同一時間只會有一個查詢在進行。
 * 網路請求只用一條背景執行緒。
 */
public final class UpdateChecker {

    public static final String REPO = "clre20/HttpHub";
    public static final String PAGE = "https://github.com/" + REPO + "/releases";
    private static final long CACHE_MILLIS = 10 * 60 * 1000L;

    public enum Status { NEWER, LATEST, DEV, FAILED }

    /**
     * 檢查結果。FAILED 時 reasonKey 是 messages.yml 的 version.reason-* 鍵，reasonArg 是附帶的變數值。
     */
    public record Result(Status status, String current, String latest, String reasonKey, String reasonArg) {
    }

    private final String current;
    private CompletableFuture<Result> cached;
    private long cachedAt;

    public UpdateChecker(String current) {
        this.current = current;
    }

    /** 取得檢查結果（10 分鐘內重複呼叫會直接用快取）。 */
    public synchronized CompletableFuture<Result> check() {
        long now = System.currentTimeMillis();
        if (cached != null && (!cached.isDone() || now - cachedAt < CACHE_MILLIS)) {
            return cached;
        }
        cachedAt = now;
        cached = fetch();
        return cached;
    }

    /** 已經有的結果（沒查過或還在查時回傳 null），不會發出網路請求。 */
    public synchronized Result lastResult() {
        return cached != null && cached.isDone() ? cached.getNow(null) : null;
    }

    public void shutdown() {
        // 無常駐線程，不需關閉
    }

    /** 讀 github.com 的轉址取得最新版本（不走 api.github.com，不受每小時 60 次限制）。 */
    private CompletableFuture<Result> fetch() {
        return UpdateLookup.latest(REPO, "UpdateCheck/" + this.current).handle((latest, err) -> {
            if (err != null) {
                return failed("version.reason-offline", "");
            }
            if (latest == null) {
                return failed("version.reason-no-release", "");
            }
            int cmp = UpdateLookup.compare(latest, this.current);
            Status status = cmp > 0 ? Status.NEWER : cmp < 0 ? Status.DEV : Status.LATEST;
            return new Result(status, this.current, latest, null, null);
        });
    }

    private Result failed(String key, String arg) {
        return new Result(Status.FAILED, current, null, key, arg);
    }

    /** 去掉標籤的 v 前綴。 */
    static String strip(String v) {
        return UpdateLookup.strip(v);
    }

    /** 比較版本號（預發布版本比正式版舊）。 */
    static int compare(String a, String b) {
        return UpdateLookup.compare(a, b);
    }
}
