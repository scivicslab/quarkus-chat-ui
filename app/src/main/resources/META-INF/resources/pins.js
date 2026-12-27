// Pinned bubbles (PinnedBubbles_261227_oo01): a "Pin" checkbox on a question typed by a person and on a turn's
// final answer, and the right pane section "Pinned" that shows their full text beside the conversation.
// A bubble is identified by its turn id and its role. app.js calls window.ChatPins where it draws bubbles.
(function () {
    "use strict";

    var chat = null;            // {projectId, chatId} whose pins are shown
    var pins = new Map();       // key(turnId, role) -> {turnId, role, content, saidAt}
    var collapsed = new Set();  // keys of the cards folded to their heading

    function el(id) { return document.getElementById(id); }
    function key(turnId, role) { return turnId + "|" + role; }

    function url(query) {
        return "api/projects/" + encodeURIComponent(chat.projectId) + "/chats/" + encodeURIComponent(chat.chatId)
                + "/pins" + (query || "");
    }

    function request(target, options) {
        return fetch(target, options).then(function (r) {
            if (!r.ok) throw new Error("HTTP " + r.status);
            return r.json();
        });
    }

    function status(text) {
        var line = el("pinned-status");
        if (line) line.textContent = text;
    }

    function bubble(turnId, role) {
        return document.querySelector("#chat-area .message[data-turn-id=\"" + turnId + "\"][data-role=\""
                + role + "\"]");
    }

    // ---- The checkbox on a bubble ----

    /** Adds a checkbox that cannot be ticked yet: the turn id of this bubble has not arrived. */
    function pending(div, role, text, saidAt) {
        if (!div || div.querySelector(":scope > .pin-check")) return;
        div.dataset.role = role;
        var label = document.createElement("label");
        label.className = "pin-check";
        label.title = "Waiting for the turn id";
        var box = document.createElement("input");
        box.type = "checkbox";
        box.disabled = true;
        box.addEventListener("change", function () {
            toggle(div.dataset.turnId, role, text, saidAt == null ? null : saidAt, box);
        });
        label.appendChild(box);
        label.appendChild(document.createTextNode("Pin"));
        div.appendChild(label);
    }

    /** The turn id arrived. Without a session part it can repeat after /clear, so such a bubble gets no checkbox. */
    function ready(div, turnId) {
        var label = div && div.querySelector(":scope > .pin-check");
        if (!label) return;
        if (!turnId || !/:s\d+:t\d+$/.test(turnId)) {
            label.remove();
            return;
        }
        div.dataset.turnId = turnId;
        label.title = "Show this in the Pinned section of the right pane";
        var box = label.querySelector("input");
        box.disabled = false;
        box.checked = pins.has(key(turnId, div.dataset.role));
        updateGoTo();
    }

    /** For a bubble whose turn id is already known, as one read back from the history is. */
    function attach(div, role, turnId, text, saidAt) {
        pending(div, role, text, saidAt);
        ready(div, turnId);
    }

    /** Removes the checkboxes whose turn id never came, such as that of a slash command's line. */
    function dropPending() {
        document.querySelectorAll("#chat-area .pin-check input:disabled").forEach(function (box) {
            box.parentNode.remove();
        });
    }

    function syncBoxes() {
        document.querySelectorAll("#chat-area .message[data-turn-id]").forEach(function (div) {
            var box = div.querySelector(":scope > .pin-check input");
            if (box) box.checked = pins.has(key(div.dataset.turnId, div.dataset.role));
        });
    }

    // ---- Saving ----

    function toggle(turnId, role, content, saidAt, box) {
        var k = key(turnId, role);
        var target = chat;
        var done;
        if (box.checked) {
            var pin = { turnId: turnId, role: role, content: content, saidAt: saidAt };
            done = request(url(), { method: "PUT", headers: { "Content-Type": "application/json" },
                body: JSON.stringify(pin) }).then(function () {
                    if (chat !== target) return;
                    pins.set(k, pin);
                    render();
                    if (window.chatUiShowRightTab) window.chatUiShowRightTab("pinned");
                    window.ChatPanes.show("panel");
                });
        } else {
            done = unpin(turnId, role);
        }
        done.catch(function (e) {
            box.checked = !box.checked;
            status("Could not save the pin: " + e.message);
        });
    }

    function unpin(turnId, role) {
        var target = chat;
        return request(url("?turnId=" + encodeURIComponent(turnId) + "&role=" + encodeURIComponent(role)),
                { method: "DELETE" }).then(function () {
            if (chat !== target) return;
            pins.delete(key(turnId, role));
            syncBoxes();
            render();
        });
    }

    /** Reads the pins of a conversation; called when the pane shows one. */
    function load(projectId, chatId) {
        var target = { projectId: projectId, chatId: chatId };
        chat = target;
        pins = new Map();
        render();
        request(url()).then(function (list) {
            if (chat !== target) return;
            list.forEach(function (p) { pins.set(key(p.turnId, p.role), p); });
            syncBoxes();
            render();
        }).catch(function (e) { status("Could not read the pins: " + e.message); });
    }

    // ---- The right pane ----

    /** Turn order: session, then turn, then the question before its answer. */
    function order(pin) {
        var m = /:s(\d+):t(\d+)$/.exec(pin.turnId);
        return m ? [Number(m[1]), Number(m[2]), pin.role === "question" ? 0 : 1] : [0, 0, 0];
    }

    function compare(a, b) {
        var x = order(a), y = order(b);
        return (x[0] - y[0]) || (x[1] - y[1]) || (x[2] - y[2]);
    }

    function title(content) {
        var line = content.split("\n").map(function (l) { return l.replace(/^[\s#>*-]+|\*+/g, "").trim(); })
                .filter(Boolean)[0] || "(no text)";
        return line.length > 60 ? line.substring(0, 60) + "..." : line;
    }

    function kind(pin) {
        var text = pin.role === "question" ? "Question" : "Answer";
        if (pin.saidAt == null) return text;
        var at = new Date(pin.saidAt);
        return text + " · " + String(at.getHours()).padStart(2, "0") + ":" + String(at.getMinutes()).padStart(2, "0");
    }

    function button(text, cls, onClick) {
        var b = document.createElement("button");
        b.type = "button";
        b.className = cls;
        b.textContent = text;
        b.addEventListener("click", onClick);
        return b;
    }

    function card(pin) {
        var k = key(pin.turnId, pin.role);
        var root = document.createElement("div");
        root.className = "pin-card" + (collapsed.has(k) ? " collapsed" : "");
        root.dataset.turnId = pin.turnId;
        root.dataset.role = pin.role;
        root.appendChild(button(title(pin.content), "pin-title", function () {
            if (!collapsed.delete(k)) collapsed.add(k);
            root.classList.toggle("collapsed");
        }));
        var tools = document.createElement("div");
        tools.className = "pin-tools";
        tools.appendChild(button("Go to", "copy-md-btn pin-goto", function () {
            var div = bubble(pin.turnId, pin.role);
            if (!div) return;
            window.ChatPanes.show("chat");
            div.scrollIntoView({ block: "start" });
            div.classList.add("pin-target");
            setTimeout(function () { div.classList.remove("pin-target"); }, 1500);
        }));
        if (window.ChatRender) tools.appendChild(window.ChatRender.copyButton(pin.content, "Copy MD"));
        tools.appendChild(button("Unpin", "copy-md-btn pin-unpin", function () {
            unpin(pin.turnId, pin.role).catch(function (e) { status("Could not remove the pin: " + e.message); });
        }));
        var when = document.createElement("span");
        when.textContent = kind(pin);
        tools.appendChild(when);
        root.appendChild(tools);
        // Formatted as the center pane formats it: an answer as Markdown, a question as the text typed.
        var body = document.createElement("div");
        body.className = "message pin-body " + (pin.role === "question" ? "user" : "assistant");
        if (pin.role === "answer" && window.ChatRender) window.ChatRender.markdown(body, pin.content);
        else body.textContent = pin.content;
        root.appendChild(body);
        return root;
    }

    function updateGoTo() {
        document.querySelectorAll("#pinned-list .pin-card").forEach(function (c) {
            var go = c.querySelector(".pin-goto");
            go.disabled = !bubble(c.dataset.turnId, c.dataset.role);
            go.title = go.disabled ? "Not in the center pane" : "Scroll the center pane to this bubble";
        });
    }

    function render() {
        var list = el("pinned-list");
        if (!list) return;
        list.textContent = "";
        Array.from(pins.values()).sort(compare).forEach(function (pin) { list.appendChild(card(pin)); });
        status(pins.size ? "" : "Tick \"Pin\" on a bubble to keep it here.");
        var option = document.querySelector("#right-tab-select option[value=\"pinned\"]");
        if (option) option.textContent = pins.size ? "Pinned (" + pins.size + ")" : "Pinned";
        updateGoTo();
    }

    window.ChatPins = { pending: pending, ready: ready, attach: attach, dropPending: dropPending, load: load,
        refresh: updateGoTo };
})();
