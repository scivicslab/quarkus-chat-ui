// The Mic button beside the message box (VoiceInputInChatUi_261231_oo01): records what the person says, has the
// server write it down and puts the text into the box, where it can be corrected before it is sent.
//
// Browsers record in different formats (WebM, MP4), so the recording is turned here into the one format the
// server takes: a WAV file of 16 kHz, 16 bit, mono.
//
// app.js asks window.ChatMic.busy() before it sends, and calls drop() when another conversation is shown.
(function () {
    "use strict";

    var RATE = 16000;
    var MAX_SECONDS = 120;
    var IDLE_TITLE = "Dictate in English or Japanese; press again to stop";

    var btn, input, note, blocked;
    // idle > asking (for the microphone) > recording > writing > idle
    var state = "idle";
    var take = null;   // the recording being made or written down; one that was dropped is no longer this one

    function show(newState) {
        state = newState;
        btn.disabled = state === "asking" || state === "writing";
        btn.classList.toggle("recording", state === "recording");
        btn.classList.toggle("writing", state === "writing");
        btn.textContent = state === "recording" ? "Stop 0:00" : state === "writing" ? "Writing…" : "🎤";
        btn.title = state === "recording" ? "Stop and write it down" : state === "writing" ? "Writing down what you said" : IDLE_TITLE;
        blocked.forEach(function (b) { b.disabled = state !== "idle"; });
    }

    // A line of its own above the buttons, until the next press or the next key.
    function notify(text, isError) {
        note.textContent = text;
        note.classList.toggle("error", isError === true);
    }

    function end(text, isError) {
        take = null;
        show("idle");
        notify(text, isError);
    }

    function whyNoMicrophone(e) {
        switch (e.name) {
            case "NotAllowedError": return "The browser did not allow the microphone. Allow it in the settings for this site.";
            case "NotFoundError": return "No microphone was found.";
            default: return "Could not use the microphone (" + e.name + ").";
        }
    }

    function start() {
        notify("");
        if (!window.isSecureContext) {
            notify("The browser allows the microphone only on localhost or https. Open this screen at http://localhost:"
                + (location.port || "80") + " or over https.", true);
            return;
        }
        if (!navigator.mediaDevices || !window.MediaRecorder) { notify("This browser cannot record.", true); return; }
        var mine = take = { recorder: null, ticker: null };
        show("asking");
        navigator.mediaDevices.getUserMedia({ audio: true }).then(function (stream) {
            record(mine, stream);
        }).catch(function (e) {
            if (mine === take) { end(whyNoMicrophone(e), true); }
        });
    }

    function record(mine, stream) {
        function release() { stream.getTracks().forEach(function (t) { t.stop(); }); }
        if (mine !== take) { release(); return; }   // dropped while the browser was asking
        var chunks = [];
        try {
            mine.recorder = new MediaRecorder(stream);
            mine.recorder.ondataavailable = function (e) { chunks.push(e.data); };
            mine.recorder.onstop = function () {   // by the button, the time limit, drop() or a lost microphone
                clearInterval(mine.ticker);
                release();
                if (mine === take) { write(mine, new Blob(chunks, { type: mine.recorder.mimeType })); }
            };
            mine.recorder.start();
        } catch (e) { release(); throw e; }
        var started = Date.now();
        show("recording");
        mine.ticker = setInterval(function () {
            var s = Math.floor((Date.now() - started) / 1000);
            btn.textContent = "Stop " + Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0");
            if (s >= MAX_SECONDS) { stop(mine); }
        }, 250);
    }

    function stop(t) { if (t && t.recorder && t.recorder.state !== "inactive") { t.recorder.stop(); } }

    function write(mine, recording) {
        show("writing");
        toWav(recording).then(function (wav) {
            return fetch("api/dictation", { method: "POST", headers: { "Content-Type": "audio/wav" }, body: wav });
        }).then(function (r) {
            if (!r.ok) { throw new Error("HTTP " + r.status); }
            return r.json();
        }).then(function (d) {
            if (mine !== take) { return; }
            end(d.text ? "" : "No speech was heard.");
            if (d.text) { insert(d.text); }
        }).catch(function () {
            if (mine === take) { end("Could not turn the recording into text. Try again.", true); }
        });
    }

    // Decoding in a 16 kHz context resamples to 16 kHz.
    function toWav(recording) {
        return recording.arrayBuffer().then(function (bytes) {
            return new OfflineAudioContext(1, 1, RATE).decodeAudioData(bytes);
        }).then(function (audio) {
            var n = Math.min(audio.length, MAX_SECONDS * RATE);
            var channels = [];
            for (var c = 0; c < audio.numberOfChannels; c++) { channels.push(audio.getChannelData(c)); }
            var wav = new DataView(new ArrayBuffer(44 + n * 2));
            function ascii(at, s) { for (var i = 0; i < s.length; i++) { wav.setUint8(at + i, s.charCodeAt(i)); } }
            ascii(0, "RIFF"); wav.setUint32(4, 36 + n * 2, true); ascii(8, "WAVEfmt ");
            wav.setUint32(16, 16, true); wav.setUint16(20, 1, true); wav.setUint16(22, 1, true);
            wav.setUint32(24, RATE, true); wav.setUint32(28, RATE * 2, true);
            wav.setUint16(32, 2, true); wav.setUint16(34, 16, true);
            ascii(36, "data"); wav.setUint32(40, n * 2, true);
            for (var i = 0; i < n; i++) {
                var sum = 0;
                for (var k = 0; k < channels.length; k++) { sum += channels[k][i]; }
                wav.setInt16(44 + i * 2, Math.max(-1, Math.min(1, sum / channels.length)) * 32767, true);
            }
            return wav.buffer;
        });
    }

    // At the cursor, apart from a Latin word on either side of it. The box is not focused on a phone: its
    // keyboard would cover the text the person is about to check.
    function insert(text) {
        var from = input.selectionStart, to = input.selectionEnd;
        if (/[!-~]$/.test(input.value.slice(0, from))) { text = " " + text; }
        if (/^[\w"'(]/.test(input.value.slice(to))) { text += " "; }
        input.setRangeText(text, from, to, "end");
        input.dispatchEvent(new Event("input", { bubbles: true }));
        if (matchMedia("(pointer: fine)").matches) { input.focus({ preventScroll: true }); }
    }

    window.ChatMic = {
        /** Whether a part of the message is still being spoken or written down. */
        busy: function () { return state !== "idle"; },
        /** Throws the recording away: its text belongs to a conversation that is no longer shown. */
        drop: function () {
            if (state === "idle") { notify(""); return; }
            var dropped = take;
            end("The recording was discarded: another conversation is shown.");
            stop(dropped);
        }
    };

    document.addEventListener("DOMContentLoaded", function () {
        btn = document.getElementById("mic-btn");
        input = document.getElementById("prompt-input");
        note = document.getElementById("mic-note");
        blocked = [document.getElementById("send-btn"), document.getElementById("queue-btn")];
        show("idle");
        input.addEventListener("input", function () { notify(""); });
        btn.addEventListener("click", function () { if (state === "recording") { stop(take); } else { start(); } });
        // A server without the dictation queue cannot write anything down: the button stays hidden.
        fetch("api/dictation").then(function (r) { return r.json(); })
            .then(function (d) { btn.hidden = !d.available; })
            .catch(function () { /* the application itself is not answering */ });
    });
})();
