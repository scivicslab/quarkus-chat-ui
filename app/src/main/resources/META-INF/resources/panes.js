// The narrow screens (ResponsiveLayout_261227_oo01): which pane a phone shows, the conversation list laid over the
// others on a tablet, the height left by the on-screen keyboard, and dragging that works with a finger as well as a mouse.
// console.css decides the layout from the width; this file only keeps the state it reads:
//   #app-body[data-pane]   "list", "chat" or "panel": the pane a phone shows. Not saved; every visit starts at "chat".
//   #app-body.list-open    the list is laid over the other panes on a tablet
//   html.keyboard-open     the on-screen keyboard is up, and --app-height is what it leaves
(function () {
    "use strict";

    // The same widths as in console.css.
    var phone = window.matchMedia("(max-width: 699px)");
    var tablet = window.matchMedia("(min-width: 700px) and (max-width: 1099px)");
    var low = window.matchMedia("(max-width: 1099px) and (max-height: 499px)");
    var KEYBOARD_MIN_PX = 150;   // a smaller loss of height is the browser's own bars

    var wideRows = document.getElementById("prompt-input").rows;
    var widePlaceholder = document.getElementById("prompt-input").placeholder;

    function body() { return document.getElementById("app-body"); }

    /** Tells console.js that the list came into view: its refresh pauses while it is out of sight. */
    function listShown() { document.dispatchEvent(new CustomEvent("chat-ui:list-shown")); }

    /** Shows one pane on a phone, and closes the list laid over the others on a tablet. No effect on a wide screen. */
    function show(pane) {
        body().setAttribute("data-pane", pane);
        document.querySelectorAll("#pane-tabs button").forEach(function (b) {
            b.setAttribute("aria-pressed", String(b.getAttribute("data-pane") === pane));
        });
        setListOpen(false);
        if (pane === "list" && phone.matches) listShown();
    }

    function setListOpen(open) {
        body().classList.toggle("list-open", open);
        if (tablet.matches) document.getElementById("dock-toggle").setAttribute("aria-expanded", String(open));
    }

    /** The menu button on a tablet. Returns false on a wide screen, where console.js folds the list instead. */
    function toggleList() {
        if (!tablet.matches) return false;
        var open = !body().classList.contains("list-open");
        setListOpen(open);
        if (open) listShown();
        return true;
    }

    /** Whether the list can be seen now. */
    function listVisible() {
        if (phone.matches) return body().getAttribute("data-pane") === "list";
        if (tablet.matches) return body().classList.contains("list-open");
        return !document.getElementById("left-dock").classList.contains("collapsed");
    }

    /**
     * Makes a handle draggable by mouse, finger or pen. Called while dragging: start(), move(dx, dy) with the distance
     * from where the drag began, and end() once at the end.
     */
    function drag(handle, cursor, start, move, end) {
        var pointer = null, startX = 0, startY = 0;
        handle.addEventListener("pointerdown", function (e) {
            if (pointer !== null || e.button !== 0) return;
            e.preventDefault();
            pointer = e.pointerId;
            startX = e.clientX;
            startY = e.clientY;
            // Keeps the drag when the pointer passes over a frame. It throws when the pointer is already gone.
            try { handle.setPointerCapture(pointer); } catch (ignored) { /* the document still gets the events */ }
            handle.classList.add("dragging");
            document.body.style.cursor = cursor;
            document.body.style.userSelect = "none";
            start();
        });
        document.addEventListener("pointermove", function (e) {
            if (e.pointerId === pointer) move(e.clientX - startX, e.clientY - startY);
        });
        function stop(e) {
            if (e.pointerId !== pointer) return;
            pointer = null;
            handle.classList.remove("dragging");
            document.body.style.cursor = "";
            document.body.style.userSelect = "";
            end();
        }
        document.addEventListener("pointerup", stop);
        document.addEventListener("pointercancel", stop);
    }

    /** A small screen starts with a box of one or two lines and a hint without keyboard shortcuts; the box still grows as one types. */
    function fitPrompt() {
        var box = document.getElementById("prompt-input");
        box.rows = low.matches ? 1 : phone.matches ? 2 : wideRows;
        box.placeholder = low.matches || phone.matches ? "Type a message…" : widePlaceholder;
    }

    /** The keyboard covers the page without resizing it, so the page is given the height that is left. */
    function followKeyboard() {
        var view = window.visualViewport;
        if (!view) return;
        function fit() {
            var root = document.documentElement;
            var up = view.scale < 1.05 && window.innerHeight - view.height > KEYBOARD_MIN_PX;
            root.classList.toggle("keyboard-open", up);
            if (up) {
                root.style.setProperty("--app-height", view.height + "px");
                window.scrollTo(0, 0);   // iOS scrolls the page to show the focused box, which now fits without it
            } else {
                root.style.removeProperty("--app-height");
            }
        }
        view.addEventListener("resize", fit);
        view.addEventListener("scroll", fit);
    }

    document.querySelectorAll("#pane-tabs button").forEach(function (b) {
        b.addEventListener("click", function () { show(b.getAttribute("data-pane")); });
    });
    document.getElementById("dock-curtain").addEventListener("click", function () { setListOpen(false); });
    document.addEventListener("keydown", function (e) {
        if (e.key === "Escape" && body().classList.contains("list-open")) setListOpen(false);
    });
    // Turning the device can bring the list into view or leave it open over a layout that has no curtain.
    [phone, tablet].forEach(function (m) {
        m.addEventListener("change", function () {
            setListOpen(false);
            if (listVisible()) listShown();
        });
    });
    low.addEventListener("change", fitPrompt);
    phone.addEventListener("change", fitPrompt);
    fitPrompt();
    followKeyboard();

    window.ChatPanes = { show: show, toggleList: toggleList, listVisible: listVisible, drag: drag };
})();
