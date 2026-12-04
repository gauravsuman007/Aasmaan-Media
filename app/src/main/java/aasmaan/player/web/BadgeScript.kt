package aasmaan.player.web

/**
 * Download status over posters, drawn BY THE APP onto the page, so no web app
 * has to know about downloads to show them: a bar along the bottom of the
 * poster with the percentage, or "On this device", above it. A poster is
 * marked when it links to a page a download is known by, or when the page
 * names a download key on it (`data-aasmaan-key`, an episode's picture); the
 * title page itself gets it on its poster. Safe to inject on every load.
 */
const val BADGE_SCRIPT = """
(() => {
  if (window.__aasmaanBadges || !window.MuxNative || !MuxNative.badges) return;
  window.__aasmaanBadges = true;
  const strip = (p) => p.replace(/^\/app\/[\w-]+/, "").replace(/^\/s\/[^\/]+/, "");
  const draw = () => {
    let list = [];
    try { list = JSON.parse(MuxNative.badges() || "[]"); } catch (e) { return; }
    const byPage = new Map(), byKey = new Map();
    for (const d of list) {
      if (d.key) byKey.set(d.key, d);
      for (const p of d.pages) if (!byPage.has(p) || d.done) byPage.set(p, d);
    }
    const wanted = new Map();
    const want = (img, d) => { const box = img && img.parentElement; if (box) wanted.set(box, d); };
    for (const a of document.querySelectorAll("a[href]")) {
      let path; try { path = strip(new URL(a.href, location.href).pathname); } catch (e) { continue; }
      const d = byPage.get(path);
      if (d) want(a.querySelector("img"), d);
    }
    for (const box of document.querySelectorAll("[data-aasmaan-key]")) {
      const d = byKey.get(box.getAttribute("data-aasmaan-key"));
      if (d) wanted.set(box, d);
    }
    const here = byPage.get(strip(location.pathname));
    if (here) want([...document.querySelectorAll("img")].find((i) => i.offsetWidth >= 90 && i.offsetHeight > i.offsetWidth * 1.2), here);
    for (const old of document.querySelectorAll(".aasmaan-dl")) if (!wanted.has(old.parentElement)) old.remove();
    for (const [box, d] of wanted) {
      let tag = box.querySelector(":scope > .aasmaan-dl");
      if (!tag) {
        if (getComputedStyle(box).position === "static") box.style.position = "relative";
        if (getComputedStyle(box).display === "inline") box.style.display = "inline-block";
        tag = document.createElement("span");
        tag.className = "aasmaan-dl";
        tag.style.cssText = "position:absolute;left:0;right:0;bottom:0;z-index:30;pointer-events:none;display:block;margin:0;padding:14px 0 0 0;background:linear-gradient(transparent,rgba(0,0,0,.9));text-align:center";
        const words = document.createElement("span");
        words.style.cssText = "display:block;margin:0;padding:0 4px 3px;font:700 10px/14px system-ui,sans-serif;color:#fff;text-shadow:0 1px 2px #000;white-space:nowrap;overflow:hidden;text-overflow:ellipsis";
        const track = document.createElement("span");
        track.style.cssText = "display:block;height:5px;margin:0;padding:0;background:rgba(255,255,255,.28)";
        const fill = document.createElement("span");
        fill.style.cssText = "display:block;height:5px;margin:0;padding:0";
        track.appendChild(fill); tag.appendChild(words); tag.appendChild(track);
        box.appendChild(tag);
      }
      const words = tag.firstChild, fill = tag.lastChild.firstChild;
      const text = d.done ? "✓ " + d.label : d.label;
      if (words.textContent !== text) words.textContent = text;
      fill.style.width = Math.round(d.fraction * 100) + "%";
      fill.style.background = d.done ? "#10b981" : "#f59e0b";
    }
  };
  draw();
  setInterval(() => { if (!document.hidden) draw(); }, 1500);
})();
"""
