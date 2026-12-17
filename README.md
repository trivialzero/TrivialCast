# TrivialCast

A tiny Android podcast player: subscribe, download, play. No ads, no accounts, no tracking.

- Search shows (Apple's public podcast directory) or paste a feed URL
- Import an OPML list of feeds
- Downloads through Android's download manager, playable offline
- Background playback with lock-screen controls, remembers your place, 1x to 2x speed

GitHub Actions builds a signed `TrivialCast.apk` on every push to `main`.
The signing key in `app/release.jks` is a personal sideload key, so each new build installs over the last one.
