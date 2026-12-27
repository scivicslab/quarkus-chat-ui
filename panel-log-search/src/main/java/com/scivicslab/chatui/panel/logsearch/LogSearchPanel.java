package com.scivicslab.chatui.panel.logsearch;

import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.pojoactor.action.CallableByActionName;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The right pane's Log Search as a panel ({@code ReloadablePanels_261227_oo01}): which conversation worked on
 * something, and what was said, over every conversation the instance recorded.
 *
 * <p>Holds nothing between calls, so the next version of this jar can take its place at any time.</p>
 *
 * <p>{@code query} takes {@code {"jdbcUrl": ..., "params": {"view": ..., ...}}}. The views are those of
 * {@link LogSearch}: {@code conversations} and {@code messages} take {@code q}; {@code turns} takes {@code q} and
 * {@code conversation}; {@code turn} and {@code trace} take {@code session} and {@code turn}; {@code entry} takes
 * {@code id}; {@code overview} and {@code index} take nothing.</p>
 */
public class LogSearchPanel implements CallableByActionName {

    /** How many hits By message shows when the page does not say. */
    private static final int MESSAGES = 100;

    /** The most it shows, however many are asked for. */
    private static final int MOST_MESSAGES = 500;

    @Override
    public ActionResult callByActionName(String actionName, String arg) {
        try {
            return switch (actionName) {
                case "describe" -> new ActionResult(true, new JSONObject()
                        .put("title", "Log Search")
                        .put("description", "To find which conversation worked on something, or what was said and where, "
                                + "search here: it covers every conversation this instance recorded, removed ones included.")
                        .toString());
                case "page" -> new ActionResult(true, page());
                case "query" -> new ActionResult(true, query(new JSONObject(arg)).toString());
                default -> new ActionResult(false, "Unknown action: " + actionName);
            };
        } catch (Exception e) {
            return new ActionResult(false, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static JSONObject query(JSONObject arg) throws Exception {
        JSONObject p = arg.getJSONObject("params");
        LogSearch search = new LogSearch(arg.getString("jdbcUrl"));
        String view = p.optString("view");
        return switch (view) {
            case "overview" -> search.overview();
            case "conversations" -> search.conversations(p.optString("q"));
            case "turns" -> search.turns(p.optString("q"), p.getString("conversation"));
            case "turn" -> search.turn(p.getLong("session"), p.getInt("turn"));
            case "messages" -> search.messages(p.optString("q"),
                    Math.min(Math.max(p.optInt("limit", MESSAGES), 1), MOST_MESSAGES));
            case "index" -> search.index();
            case "trace" -> search.trace(p.getLong("session"), p.getInt("turn"));
            case "entry" -> search.entry(p.getLong("id"));
            default -> throw new IllegalArgumentException("unknown view: " + view);
        };
    }

    private static String page() throws IOException {
        try (InputStream in = LogSearchPanel.class.getResourceAsStream("page.html")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
