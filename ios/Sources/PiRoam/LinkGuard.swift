import Foundation

// WebKit does not call the navigation or new-window delegates for target=_blank
// anchors (Pi Roam markdown links use rel=noopener) and drops mailto before
// them. Turn those clicks into top-level navigations the Swift guard handles;
// mailto and tel go to the host through the openExternal message handler.
// about:blank popups (Pi Roam's browser sign-in tab) get a placeholder whose
// location routes through the same guard.
enum LinkGuard {
    static let script = #"""
    (function () {
      if (window.__piroamLinkGuard) return;
      window.__piroamLinkGuard = true;
      var nativeOpen = window.open;
      function route(url) {
        try {
          var u = new URL(url, location.href);
          if (u.protocol === "mailto:" || u.protocol === "tel:") {
            window.webkit.messageHandlers.openExternal.postMessage(u.href);
            return true;
          }
          if (u.protocol !== "http:" && u.protocol !== "https:") return false;
          location.assign(u.href);
          return true;
        } catch (e) {
          return false;
        }
      }
      function placeholderTab() {
        var closed = false;
        var loc = {
          _href: "about:blank",
          get href() { return this._href; },
          set href(v) { this._href = String(v); if (!closed) route(this._href); },
          assign: function (v) { this.href = v; },
          replace: function (v) { this.href = v; },
        };
        return {
          get closed() { return closed; },
          get location() { return loc; },
          set location(v) {
            if (typeof v === "string") loc.href = v;
            else if (v && typeof v.href === "string") loc.href = v.href;
          },
          close: function () { closed = true; },
          focus: function () {},
          opener: null,
        };
      }
      document.addEventListener("click", function (event) {
        if (event.defaultPrevented) return;
        var el = event.target;
        while (el && el.nodeType === 1 && el.tagName !== "A") el = el.parentElement;
        if (!el || el.tagName !== "A") return;
        if (el.hasAttribute("download")) return;
        var href = el.getAttribute("href");
        if (!href) return;
        var u;
        try { u = new URL(href, location.href); } catch (e) { return; }
        var blank = el.target && el.target !== "" && el.target !== "_self";
        var sameOrigin = (u.protocol === "http:" || u.protocol === "https:") && u.origin === location.origin;
        if (sameOrigin && !blank) return;
        if (u.protocol !== "http:" && u.protocol !== "https:" && u.protocol !== "mailto:" && u.protocol !== "tel:") return;
        if (route(href)) {
          event.preventDefault();
          event.stopPropagation();
        }
      }, true);
      window.open = function (url, target, features) {
        var text = url === undefined || url === null ? "" : String(url).trim();
        if (text === "" || text === "about:blank") return placeholderTab();
        if (route(text)) return null;
        return nativeOpen.call(window, url, target, features);
      };
    })();
    """#
}
