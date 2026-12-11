// Playback diagnostics. Every line is prefixed WPDIAG and goes out through console.log, which
// GeckoView forwards to logcat (consoleOutput) and from there into the app's log file.
//
// The point is to answer the one question the native side cannot: when Spotify skips a track
// with "Spotify can't play this right now", was the browser refusing to start it (autoplay),
// did the media element fail (network/decode), or did DRM fail? Those three look identical
// from Java.
(function () {
  if (window.__wpDiag) return;
  window.__wpDiag = 1;

  var start = Date.now();

  function log() {
    try {
      var parts = [];
      for (var i = 0; i < arguments.length; i++) parts.push(String(arguments[i]));
      console.log(
        "WPDIAG +" + ((Date.now() - start) / 1000).toFixed(1) + "s " + parts.join(" ")
      );
    } catch (e) {
      // Never disturb playback because logging failed.
    }
  }

  function src(el) {
    try {
      return String(el.currentSrc || el.src || "(none)").slice(0, 140);
    } catch (e) {
      return "?";
    }
  }

  log("init", location.href, "visibility=" + document.visibilityState);
  try {
    log("autoplayPolicy", navigator.getAutoplayPolicy("mediaelement"));
  } catch (e) {
    log("autoplayPolicy unavailable");
  }

  // 1. play() is called for every track. A rejection here is what the player turns into a
  //    skip, so the rejection reason is the single most useful line we can capture.
  var origPlay = HTMLMediaElement.prototype.play;
  if (origPlay) {
    HTMLMediaElement.prototype.play = function () {
      var el = this;
      var result;
      try {
        result = origPlay.apply(el, arguments);
      } catch (e) {
        log("play threw", e && e.name, e && e.message, src(el));
        throw e;
      }
      if (result && typeof result.then === "function") {
        result.then(
          function () {
            log("play ok", src(el));
          },
          function (e) {
            log("play REJECTED", e && e.name, e && e.message, src(el));
          }
        );
      }
      return result;
    };
  }

  // 2. Media element failures (network, decode, DRM) do not bubble; capture phase catches them.
  window.addEventListener(
    "error",
    function (ev) {
      var el = ev.target;
      if (!el || (el.tagName !== "AUDIO" && el.tagName !== "VIDEO")) return;
      var err = el.error;
      log(
        "media ERROR",
        "code=" + (err && err.code),
        "msg=" + (err && err.message),
        "networkState=" + el.networkState,
        "readyState=" + el.readyState,
        src(el)
      );
    },
    true
  );

  // 3. DRM. Songs need Widevine, ads usually do not, so a failure here explains "songs skip
  //    but the ad plays" while looking like nothing at all from the outside.
  if (navigator.requestMediaKeySystemAccess) {
    var origRmsa = navigator.requestMediaKeySystemAccess;
    try {
      navigator.requestMediaKeySystemAccess = function (keySystem, configs) {
        var result = origRmsa.call(this, keySystem, configs);
        if (result && typeof result.then === "function") {
          result.then(
            function () {
              log("EME ok", keySystem);
            },
            function (e) {
              log("EME FAIL", keySystem, e && e.name, e && e.message);
            }
          );
        }
        return result;
      };
    } catch (e) {
      log("could not hook EME", e && e.message);
    }
  }

  // 4. Whether Gecko still reports the page as visible while the app is backgrounded: timer
  //    throttling and Spotify's own visibility handling both key off this.
  document.addEventListener("visibilitychange", function () {
    log("visibility", document.visibilityState, "hidden=" + document.hidden);
  });

  // 5. Heartbeat. paused=false with a clock that is not moving is the difference between
  //    "playing" and "stalled", which is what a skip looks like from the outside.
  if (window.top === window) {
    setInterval(function () {
      var els = document.querySelectorAll("audio, video");
      if (!els.length) {
        log("hb no media element");
        return;
      }
      var el = els[0];
      var buffered = 0;
      try {
        buffered = el.buffered.length ? el.buffered.end(el.buffered.length - 1) : 0;
      } catch (e) {}
      log(
        "hb",
        "paused=" + el.paused,
        "t=" + (el.currentTime || 0).toFixed(1),
        "buffered=" + buffered.toFixed(1),
        "ready=" + el.readyState,
        "net=" + el.networkState,
        "err=" + (el.error && el.error.code),
        "vis=" + document.visibilityState
      );
    }, 5000);
  }
})();
