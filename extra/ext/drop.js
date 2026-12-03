(function () {
  "use strict";
  if (window.__cpDropper) return;
  window.__cpDropper = true;
  var port = browser.runtime.connectNative("browser");

  function toFile(b64, name, mime) {
    var bin = atob(b64), n = bin.length, bytes = new Uint8Array(n);
    for (var i = 0; i < n; i++) bytes[i] = bin.charCodeAt(i);
    return new File([bytes], name, { type: mime || "application/octet-stream" });
  }
  function fire(el, type, dt, x, y) {
    el.dispatchEvent(new DragEvent(type, {
      bubbles: true, cancelable: true, composed: true,
      dataTransfer: dt, clientX: x, clientY: y
    }));
  }

  port.onMessage.addListener(function (m) {
    if (!m || m.type !== "drop") return;
    try {
      var dpr = window.devicePixelRatio || 1;
      var x = m.x / dpr, y = m.y / dpr;
      var el = document.elementFromPoint(x, y) || document.body;
      var dt = new DataTransfer();
      dt.items.add(toFile(m.data, m.name, m.mime));
      fire(el, "dragenter", dt, x, y);
      fire(el, "dragover", dt, x, y);
      setTimeout(function () {
        fire(el, "dragover", dt, x, y);
        fire(el, "drop", dt, x, y);
      }, 120);
    } catch (e) {
      port.postMessage({ type: "error", message: String(e) });
    }
  });
})();