// Runs only in tabs PAA opened (URL marked #paa-shop): shops like Zepto/Instamart draw their results on the next
// animation frame, which never comes in a hidden background tab. Let frames run on a timer and report the page as
// visible so the results appear. The owner's own tabs (no marker) are untouched.
(() => {
  if (!location.hash.includes("paa-shop")) return;
  const raf = (cb) => setTimeout(() => cb(performance.now()), 16);
  window.requestAnimationFrame = raf;
  window.cancelAnimationFrame = (id) => clearTimeout(id);
  Object.defineProperty(document, "visibilityState", { get: () => "visible" });
  Object.defineProperty(document, "hidden", { get: () => false });
})();
