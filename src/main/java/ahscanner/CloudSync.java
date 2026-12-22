package ahscanner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.zip.GZIPInputStream;

/**
 * Downloads the database that the GitHub workflow keeps as the asset ah.db.gz of the release "data",
 * and loads it into the local database. Needs github.repo (owner/name) and, for a private repo,
 * github.token: a fine-grained token with read-only "Contents" access to that repo.
 */
public final class CloudSync {
    private final Config cfg;
    private final Database db;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER) // the asset redirects to storage that rejects our token
            .connectTimeout(Duration.ofSeconds(20)).build();
    private final ObjectMapper json = new ObjectMapper();
    private String lastAssetUpdate = "";

    public CloudSync(Config cfg, Database db) {
        if (cfg.githubRepo.isEmpty()) throw new IllegalStateException("Set github.repo in config.properties for sync mode");
        this.cfg = cfg;
        this.db = db;
    }

    /** Returns true if a newer cloud database was loaded. */
    public boolean pull() throws Exception {
        HttpResponse<String> rel = http.send(api("https://api.github.com/repos/" + cfg.githubRepo + "/releases/tags/data")
                .header("Accept", "application/vnd.github+json").build(), HttpResponse.BodyHandlers.ofString());
        if (rel.statusCode() == 404) {
            Main.log("Sync: no cloud database yet (has the workflow run once?), or github.token can't see the repo");
            return false;
        }
        if (rel.statusCode() != 200) throw new IllegalStateException("GitHub API HTTP " + rel.statusCode() + ": " + rel.body());
        JsonNode asset = null;
        for (JsonNode a : json.readTree(rel.body()).path("assets")) {
            if ("ah.db.gz".equals(a.path("name").asText())) asset = a;
        }
        if (asset == null) { Main.log("Sync: release has no ah.db.gz yet"); return false; }
        String updated = asset.path("updated_at").asText();
        if (updated.equals(lastAssetUpdate)) { Main.log("Sync: cloud database unchanged"); return false; }

        // the asset API answers with a redirect to a signed storage URL, fetched without our token
        HttpResponse<Void> redirect = http.send(api(asset.path("url").asText())
                .header("Accept", "application/octet-stream").build(), HttpResponse.BodyHandlers.discarding());
        String location = redirect.headers().firstValue("location").orElse(null);
        HttpResponse<InputStream> data = location != null
                ? http.send(HttpRequest.newBuilder(URI.create(location)).timeout(Duration.ofMinutes(5)).build(), HttpResponse.BodyHandlers.ofInputStream())
                : http.send(api(asset.path("url").asText()).header("Accept", "application/octet-stream").build(), HttpResponse.BodyHandlers.ofInputStream());
        if (data.statusCode() != 200) throw new IllegalStateException("Download HTTP " + data.statusCode());

        Path tmp = Path.of(cfg.dbPath).toAbsolutePath().resolveSibling("cloud.db");
        try (InputStream in = new GZIPInputStream(data.body()); OutputStream out = Files.newOutputStream(tmp)) {
            in.transferTo(out);
        }
        db.restoreFrom(tmp);
        Files.deleteIfExists(tmp);
        lastAssetUpdate = updated;
        Main.log("Sync: loaded cloud database from " + updated + " (" + asset.path("size").asLong() / 1024 + " KB compressed)");
        return true;
    }

    private HttpRequest.Builder api(String url) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(5))
                .header("X-GitHub-Api-Version", "2022-11-28");
        if (!cfg.githubToken.isEmpty()) b.header("Authorization", "Bearer " + cfg.githubToken);
        return b;
    }
}
