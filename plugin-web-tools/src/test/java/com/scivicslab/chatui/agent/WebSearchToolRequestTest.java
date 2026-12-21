package com.scivicslab.chatui.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpRequest;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * What web_search sends to DuckDuckGo and how it reads the answer. DuckDuckGo answers a GET to its HTML endpoint
 * with its bot check (HTTP 202, a picture-choosing form posted to anomaly.js) and a POST with results; the tool used
 * to send a GET and read the bot check as a page with no results.
 */
@Tag("WebSearchByPost_261221_oo01")
@DisplayName("web_search の DuckDuckGo への要求と、応答の読み方")
class WebSearchToolRequestTest {

    /** The bot check DuckDuckGo returned to a GET from 5.12 on 2026-12-21, cut down to the parts that identify it. */
    static final String BOT_CHECK = """
            <!DOCTYPE html><html><head><title>DuckDuckGo</title></head><body>
            <div class="anomaly-modal__title">Unfortunately, bots use DuckDuckGo too.</div>
            <form id="img-form" action="//duckduckgo.com/anomaly.js?sv=html&cc=sre&q=x" target="ifr" method="POST"></form>
            <form id="challenge-form" action="//duckduckgo.com/anomaly.js?sv=html&cc=sre&q=x" method="POST"></form>
            </body></html>""";

    static final String TWO_RESULTS = """
            <html><body>
            <div class="result results_links web-result">
              <h2 class="result__title"><a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fquarkus.io%2Fblog%2F&rut=a">Quarkus blog</a></h2>
              <a class="result__snippet">Quarkus 3 release notes</a>
            </div>
            <div class="result results_links web-result">
              <h2 class="result__title"><a class="result__a" href="https://github.com/quarkusio/quarkus/releases">Releases</a></h2>
              <a class="result__snippet">Release list</a>
            </div>
            </body></html>""";

    @Test
    @DisplayName("検索は POST で、本文に q= を入れて送る")
    void searchIsPostedWithTheQueryInTheBody() {
        HttpRequest request = WebSearchTool.searchRequest("Quarkus 3");
        assertEquals("POST", request.method());
        assertEquals("https://html.duckduckgo.com/html/", request.uri().toString());
        assertEquals("application/x-www-form-urlencoded",
                request.headers().firstValue("Content-Type").orElse(""));
        assertEquals("q=Quarkus+3".length(), request.bodyPublisher().orElseThrow().contentLength());
    }

    @Test
    @DisplayName("HTTP 202 の bot 確認のページは、結果なしではなく例外になる")
    void theBotCheckWith202IsAnError() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> WebSearchTool.readResponse(202, BOT_CHECK, 10));
        assertTrue(e.getMessage().contains("bot check"), e.getMessage());
    }

    @Test
    @DisplayName("HTTP 200 で返った bot 確認のページも例外になる")
    void theBotCheckWith200IsAnError() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> WebSearchTool.readResponse(200, BOT_CHECK, 10));
        assertTrue(e.getMessage().contains("bot check"), e.getMessage());
    }

    @Test
    @DisplayName("結果のページからは、結果が順に読める")
    void aResultPageGivesItsResults() {
        List<WebSearchTool.Result> results = WebSearchTool.readResponse(200, TWO_RESULTS, 10);
        assertEquals(2, results.size());
        assertEquals("https://quarkus.io/blog/", results.get(0).url());
        assertEquals("Releases", results.get(1).title());
    }
}
