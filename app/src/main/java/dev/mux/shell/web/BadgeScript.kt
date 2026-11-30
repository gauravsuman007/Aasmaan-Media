package dev.mux.shell.web

/**
 * "Downloaded" over posters, drawn BY THE APP onto the page, so no web app has
 * to know about downloads to show them. A poster is badged when it links to a
 * page a download is known by; the title page itself gets one on its poster.
 * Idempotent: safe to inject again on every page load.
 */
const val BADGE_SCRIPT = """
(() => {
  if (window.__aasmaanBadges || !window.MuxNative || !MuxNative.badges) return;
  window.__aasmaanBadges = true;
  const strip = (p) => p.replace(/^\/app\/[\w-]+/, "");
  const draw = () => {
    let list = [];
    try { list = JSON.parse(MuxNative.badges() || "[]"); } catch (e) { return; }
    const byPage = new Map();
    for (const d of list) for (const p of d.pages) if (!byPage.has(p) || d.done) byPage.set(p, d);
    const wanted = new Map();
    const want = (img, d) => { const box = img && img.parentElement; if (box) wanted.set(box, d); };
    for (const a of document.querySelectorAll("a[href]")) {
      let path; try { path = strip(new URL(a.href, location.href).pathname); } catch (e) { continue; }
      const d = byPage.get(path);
      if (d) want(a.querySelector("img"), d);
    }
    const here = byPage.get(strip(location.pathname));
    if (here) want([...document.querySelectorAll("img")].find((i) => i.offsetWidth >= 90 && i.offsetHeight > i.offsetWidth * 1.2), here);
    for (const old of document.querySelectorAll(".aasmaan-dl")) if (!wanted.has(old.parentElement)) old.remove();
    for (const [box, d] of wanted) {
      let tag = box.querySelector(":scope > .aasmaan-dl");
      if (!tag) {
        if (getComputedStyle(box).position === "static") box.style.position = "relative";
        tag = document.createElement("span");
        tag.className = "aasmaan-dl";
        tag.style.cssText = "position:absolute;left:6px;bottom:6px;z-index:30;pointer-events:none;border-radius:6px;padding:2px 6px;font:700 10px/14px system-ui,sans-serif;color:#fff;box-shadow:0 1px 4px rgba(0,0,0,.6)";
        box.appendChild(tag);
      }
      const text = (d.done ? "\u2713 Downloaded" : "\u2193 " + d.percent + "%") + (d.count > 1 ? " \u00b7 " + d.count : "");
      if (tag.textContent !== text) tag.textContent = text;
      tag.style.background = d.done ? "#059669" : "rgba(0,0,0,.85)";
    }
  };
  draw();
  setInterval(() => { if (!document.hidden) draw(); }, 1500);
})();
"""
