// Whether this page is running inside the Android app (a Trusted Web
// Activity), which can shrink a video on the phone itself and keep going in
// the background, something a web page can't do: Android and Chrome pause or
// throw away a page that isn't on screen.
//
// Chrome gives the app's first page the referrer android-app://<package>/.
// Later pages in the same app session lose it, so it is kept for the session.

const PACKAGE = 'io.github.dubsector.videoshrinker';
const KEY = 'in-android-app';

export function inAndroidApp(): boolean {
  const fromApp = document.referrer.startsWith(`android-app://${PACKAGE}`);
  try {
    if (fromApp) sessionStorage.setItem(KEY, '1');
    return fromApp || sessionStorage.getItem(KEY) === '1';
  } catch {
    return fromApp;
  }
}

// Opens the app's own "Shrink in the background" screen (ShrinkActivity in
// android/), which asks for a video and shrinks it there. An app build
// without that screen leaves the user on this page.
export const BACKGROUND_SHRINK_URL =
  `intent://pick#Intent;scheme=videoshrinker;package=${PACKAGE};` +
  `S.browser_fallback_url=${encodeURIComponent(location.href.split('#')[0])};end`;
