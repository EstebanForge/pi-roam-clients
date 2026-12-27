(function () {
  if (window.__piroamLinkGuard) return;
  window.__piroamLinkGuard = true;

  var nativeOpen = window.open;
  var OPEN_ENDPOINT = "__OPEN_ENDPOINT__";

  // WebKit does not route target=_blank anchors (and rel=noopener ones in
  // particular) to the native new-window or navigation hooks. Turn them into
  // a top-level navigation attempt instead: the Rust guard rewrites links to
  // the Pi Roam server origin onto the loopback origin, opens every other
  // origin in the system browser, and cancels the navigation. mailto links
  // never reach the navigation hook, so they use the loopback open bridge.
  function route(url) {
    try {
      var u = new URL(url, location.href);
      if (u.protocol === "mailto:") {
        if (OPEN_ENDPOINT) {
          fetch(OPEN_ENDPOINT + "?url=" + encodeURIComponent(u.href), {
            mode: "no-cors",
            keepalive: true,
          }).catch(function () {});
        }
        return true;
      }
      if (u.protocol !== "http:" && u.protocol !== "https:") return false;
      location.assign(u.href);
      return true;
    } catch (e) {
      return false;
    }
  }

  document.addEventListener(
    "click",
    function (event) {
      if (event.defaultPrevented) return;
      var el = event.target;
      while (el && el.nodeType === 1 && el.tagName !== "A") el = el.parentElement;
      if (!el || el.tagName !== "A") return;
      var href = el.getAttribute("href");
      if (!href) return;
      var u;
      try {
        u = new URL(href, location.href);
      } catch (e) {
        return;
      }
      var blank = el.target && el.target !== "" && el.target !== "_self";
      var sameOrigin = (u.protocol === "http:" || u.protocol === "https:") && u.origin === location.origin;
      if (sameOrigin && !blank) return;
      if (u.protocol !== "http:" && u.protocol !== "https:" && u.protocol !== "mailto:") return;
      if (route(href)) {
        event.preventDefault();
        event.stopPropagation();
      }
    },
    true,
  );

  window.open = function (url, target, features) {
    if (!url || String(url).trim() === "" || String(url).trim() === "about:blank") {
      return nativeOpen.call(window, url, target, features);
    }
    if (route(url)) return null;
    return nativeOpen.call(window, url, target, features);
  };
})();
