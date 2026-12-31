package com.scivicslab.chatui.core.actor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.json.JSONObject;

import com.scivicslab.chatui.kernel.StateOwner;

/**
 * The model the AI-workspace's Settings screen names for the tools' small work, the one html-saurus translates with
 * ({@code <workspace-url>/api/settings/translation-model}, {@code {"model": "..."}}). A project whose Helper model is
 * Auto follows it ({@code ProjectDefaultAndHelperModel_261228_oo01}), so one change there reaches every project.
 *
 * <p>The setting is read again when the last reading is older than {@link #MAX_AGE}. While the workspace does not
 * answer, the last value read stays.</p>
 */
final class WorkspaceHelperModel {

    private static final Logger LOG = Logger.getLogger(WorkspaceHelperModel.class.getName());

    /** The path the workspace answers the setting at. */
    static final String PATH = "/api/settings/translation-model";

    static final Duration MAX_AGE = Duration.ofSeconds(5);

    /** What is remembered of the setting, run by one actor; the HTTP read is done outside it, on the caller's thread. */
    private static final class Setting {
        String model;
        /** When the workspace was last asked, answered or not; {@code null} before the first time. */
        Long askedAt;
        String reportedMissing;
    }

    private final URI uri;
    private final long maxAgeNanos;
    private final StateOwner<Setting> setting = new StateOwner<>("workspace-helper-model", new Setting());
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();

    /** @param workspaceUrl the AI-workspace's base URL; {@code null} or blank when there is none, and then no model is named */
    WorkspaceHelperModel(String workspaceUrl) {
        this(workspaceUrl, MAX_AGE);
    }

    WorkspaceHelperModel(String workspaceUrl, Duration maxAge) {
        this.uri = workspaceUrl == null || workspaceUrl.isBlank() ? null
                : URI.create(workspaceUrl.strip().replaceAll("/+$", "") + PATH);
        this.maxAgeNanos = maxAge.toNanos();
    }

    /** @return the model named on the Settings screen, or {@code null} when none is, or none could be read yet */
    String current() {
        if (uri == null) return null;
        long now = System.nanoTime();
        // The caller that finds the reading too old takes the next one on itself; the others go on with the last value.
        boolean mine = setting.ask(s -> {
            if (s.askedAt != null && now - s.askedAt < maxAgeNanos) return false;
            s.askedAt = now;
            return true;
        });
        if (mine) read();
        return setting.ask(s -> s.model);
    }

    private void read() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                LOG.fine(() -> "The workspace answered " + r.statusCode() + " at " + uri + "; the last helper model stays");
                return;
            }
            String named = new JSONObject(r.body()).optString("model", "").strip();
            setting.run(s -> s.model = named.isEmpty() ? null : named);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.log(Level.FINE, "The workspace could not be read at " + uri + "; the last helper model stays", e);
        }
    }

    /** Says in the log, once for each model, that the servers do not offer the one the workspace names. */
    void reportMissing(String model) {
        boolean first = setting.ask(s -> {
            if (model.equals(s.reportedMissing)) return false;
            s.reportedMissing = model;
            return true;
        });
        if (first) LOG.warning("No LLM server offers " + model + ", the model the AI-workspace's Settings name; "
                + "projects whose Helper model is Auto use this instance's own choice");
    }
}
