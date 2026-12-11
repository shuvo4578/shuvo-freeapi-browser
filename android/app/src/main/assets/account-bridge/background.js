/**
 * Only the background script may read cookies, including HttpOnly ones.
 * The content script asks for the jars and forwards them to the Android app,
 * which keeps the message tied to its own GeckoSession.
 */
browser.runtime.onMessage.addListener((request) => {
  if (!request || request.type !== "get-cookies") return undefined;

  const read = (domain) =>
    browser.cookies.getAll({ domain }).catch(() => []);

  return Promise.all([read("claude.ai"), read("google.com")]).then(([claude, google]) => ({
    type: "cookies",
    claude: claude.map((cookie) => ({
      name: cookie.name,
      value: cookie.value,
      domain: cookie.domain,
      path: cookie.path,
      secure: cookie.secure,
      httpOnly: cookie.httpOnly,
      expirationDate: cookie.expirationDate || null
    })),
    google: google.map((cookie) => ({
      name: cookie.name,
      value: cookie.value,
      domain: cookie.domain
    }))
  }));
});
