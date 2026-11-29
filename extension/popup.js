chrome.storage.local.get(["status", "at"]).then(({ status, at }) => {
  document.getElementById("s").textContent = (status || "starting") + (at ? " · " + new Date(at).toLocaleTimeString() : "");
});
