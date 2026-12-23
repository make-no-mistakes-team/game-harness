/** Only the verified desktop document can request interactive fullscreen. */
function allowPresentation(window, origin, sender, permission, details) {
  if (permission !== "fullscreen" || !origin || !window || window.isDestroyed()
      || !sender || sender !== window.webContents || !details?.isMainFrame) return false;
  const page = origin + "/";
  return sender.getURL() === page && details.requestingUrl === page;
}

module.exports = { allowPresentation };
