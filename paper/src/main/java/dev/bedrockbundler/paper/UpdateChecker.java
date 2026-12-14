package dev.bedrockbundler.paper;

import dev.bedrockbundler.common.version.UpdateCheck;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Asks Modrinth for a newer BedrockBundler release at startup and every 12 hours, and tells the console and admins
 * who join. Only the plugin's own version is sent (in the User-Agent); config key {@code update-check} turns it off.
 */
final class UpdateChecker implements Listener {

    private static final long INTERVAL_HOURS = 12;

    private final BedrockBundlerPlugin plugin;
    private final String current;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "BedrockBundler-UpdateCheck");
        thread.setDaemon(true);
        return thread;
    });
    private volatile UpdateCheck.Update update;

    UpdateChecker(BedrockBundlerPlugin plugin) {
        this.plugin = plugin;
        this.current = plugin.getPluginMeta().getVersion();
    }

    void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        executor.scheduleWithFixedDelay(this::check, 0, INTERVAL_HOURS, TimeUnit.HOURS);
    }

    void stop() {
        executor.shutdownNow();
    }

    /** The newer release found by the last check, or null. */
    UpdateCheck.Update update() {
        return update;
    }

    private void check() {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(UpdateCheck.VERSIONS_URL))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", UpdateCheck.userAgent(current))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                plugin.getLogger().fine("Update check: HTTP " + response.statusCode());
                return;
            }
            UpdateCheck.Update found = UpdateCheck.newest(response.body(), current, "paper");
            UpdateCheck.Update known = update;
            if (found != null && (known == null || !found.version().equals(known.version()))) {
                update = found;
                plugin.getLogger().info(message(found));
            }
        } catch (IOException | RuntimeException e) {
            // Offline servers and Modrinth outages are normal; never bother the console with them.
            plugin.getLogger().log(Level.FINE, "Update check failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    String message(UpdateCheck.Update found) {
        return "BedrockBundler " + found.version() + (found.type().equals("release") ? "" : " (" + found.type() + ")")
                + " is available (running " + current + "): " + found.url();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UpdateCheck.Update found = update;
        Player player = event.getPlayer();
        if (found != null && player.hasPermission("bedrockbundler.admin")) {
            player.sendMessage("[BedrockBundler] " + message(found));
        }
    }
}
